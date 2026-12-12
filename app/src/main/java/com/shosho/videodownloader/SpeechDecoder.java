package com.shosho.videodownloader;

import android.content.Context;
import android.media.*;
import android.net.Uri;
import java.io.*;
import java.nio.*;

/** Streams decoded audio to mono 16 kHz float PCM without loading the recording into RAM. */
final class SpeechDecoder {
    interface Cancellation { void check() throws IOException; }
    static void decode(Context context, Uri uri, File out, Cancellation cancel) throws IOException {
        try (InputStream stream=context.getContentResolver().openInputStream(uri)) {
            if(stream==null) throw new IOException("Cannot open audio. Choose it again.");
            BufferedInputStream input=new BufferedInputStream(stream); input.mark(12);
            byte[] header=new byte[12]; int n=read(input,header,12); input.reset();
            if(n==12 && new String(header,0,4,"US-ASCII").equals("RIFF") && new String(header,8,4,"US-ASCII").equals("WAVE")) {
                wav(input,out,cancel); return;
            }
        }
        MediaExtractor extractor=new MediaExtractor(); MediaCodec codec=null;
        try (OutputStream stream=new BufferedOutputStream(new FileOutputStream(out),65536)) {
            extractor.setDataSource(context,uri,null);
            MediaFormat format=null;
            for(int i=0;i<extractor.getTrackCount();i++) {
                MediaFormat candidate=extractor.getTrackFormat(i);
                if(candidate.getString(MediaFormat.KEY_MIME).startsWith("audio/")) { format=candidate; extractor.selectTrack(i); break; }
            }
            if(format==null) throw new IOException("This file has no supported audio track.");
            codec=MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)); codec.configure(format,null,null,0); codec.start();
            Resampler writer=null; MediaCodec.BufferInfo info=new MediaCodec.BufferInfo(); boolean inputDone=false,outputDone=false;
            long last=System.nanoTime();
            while(!outputDone) {
                cancel.check();
                if(!inputDone) {
                    int index=codec.dequeueInputBuffer(10000);
                    if(index>=0) {
                        ByteBuffer buffer=codec.getInputBuffer(index); buffer.clear();
                        int count=extractor.readSampleData(buffer,0);
                        if(count<0) { codec.queueInputBuffer(index,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone=true; }
                        else { codec.queueInputBuffer(index,0,count,extractor.getSampleTime(),0); extractor.advance(); }
                    }
                }
                int index=codec.dequeueOutputBuffer(info,10000);
                if(index==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { writer=new Resampler(stream,codec.getOutputFormat()); last=System.nanoTime(); }
                if(index>=0) {
                    if(writer==null) writer=new Resampler(stream,codec.getOutputFormat());
                    ByteBuffer buffer=codec.getOutputBuffer(index); buffer.position(info.offset); buffer.limit(info.offset+info.size);
                    writer.accept(buffer.order(ByteOrder.LITTLE_ENDIAN));
                    outputDone=(info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;
                    codec.releaseOutputBuffer(index,false); last=System.nanoTime();
                }
                if(System.nanoTime()-last>30_000_000_000L) throw new IOException("Audio decoding stopped responding.");
            }
        } finally { if(codec!=null) { try { codec.stop(); } catch(Exception ignored) {} codec.release(); } extractor.release(); }
        if(out.length()==0) throw new IOException("This file contains no audio.");
    }
    static int read(InputStream in,byte[] b,int wanted) throws IOException { int total=0,n; while(total<wanted && (n=in.read(b,total,wanted-total))!=-1) total+=n; return total; }
    private static void skip(InputStream in,long length) throws IOException { while(length>0) { long n=in.skip(length); if(n==0) { if(in.read()<0) throw new EOFException("Incomplete WAV file"); n=1; } length-=n; } }
    static void wav(InputStream in,File out,Cancellation cancel) throws IOException {
        skip(in,12); int rate=0,channels=0,bits=0,type=0; boolean data=false;
        try(OutputStream stream=new BufferedOutputStream(new FileOutputStream(out),65536)) {
            byte[] chunk=new byte[8];
            while(read(in,chunk,8)==8) {
                cancel.check(); String name=new String(chunk,0,4,"US-ASCII"); long size=Integer.toUnsignedLong(ByteBuffer.wrap(chunk,4,4).order(ByteOrder.LITTLE_ENDIAN).getInt());
                if(name.equals("fmt ")) {
                    if(size<16 || size>65536) throw new IOException("Unsupported WAV format");
                    byte[] fmt=new byte[(int)size]; if(read(in,fmt,fmt.length)!=fmt.length) throw new EOFException();
                    ByteBuffer b=ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN);
                    type=Short.toUnsignedInt(b.getShort()); channels=Short.toUnsignedInt(b.getShort());rate=b.getInt(); b.position(14); bits=Short.toUnsignedInt(b.getShort());
                    if(type==65534 && size>=40) type=Short.toUnsignedInt(b.getShort(24));
                } else if(name.equals("data")) {
                    if(rate<=0 || channels<1 || !(type==1 || type==3)) throw new IOException("Only PCM or float WAV audio is supported.");
                    int encoding=type==3 && bits==32 ? AudioFormat.ENCODING_PCM_FLOAT : bits==16 ? AudioFormat.ENCODING_PCM_16BIT : bits==24 ? 21 : bits==32 ? 22 : bits==8 ? AudioFormat.ENCODING_PCM_8BIT : 0;
                    if(encoding==0) throw new IOException("Unsupported WAV sample size");
                    Resampler writer=new Resampler(stream,rate,channels,encoding);
                    byte[] buffer=new byte[4096*channels*(bits/8)];
                    while(size>0) { cancel.check(); int count=read(in,buffer,(int)Math.min(size,buffer.length)); if(count==0) throw new EOFException("Incomplete WAV audio"); writer.accept(ByteBuffer.wrap(buffer,0,count).order(ByteOrder.LITTLE_ENDIAN));size-=count; }
                    data=true; break;
                } else skip(in,size);
                if((size&1)!=0) skip(in,1);
            }
        }
        if(!data || out.length()==0) throw new IOException("This WAV contains no audio.");
    }
    static final class Resampler {
        final OutputStream output; final int rate,channels,encoding,width; int filled; double sum;
        Resampler(OutputStream out,MediaFormat f) throws IOException { this(out,f.getInteger(MediaFormat.KEY_SAMPLE_RATE),f.getInteger(MediaFormat.KEY_CHANNEL_COUNT),f.containsKey(MediaFormat.KEY_PCM_ENCODING)?f.getInteger(MediaFormat.KEY_PCM_ENCODING):AudioFormat.ENCODING_PCM_16BIT); }
        Resampler(OutputStream out,int rate,int channels,int encoding) throws IOException {
            this.output=out;this.rate=rate;this.channels=channels;this.encoding=encoding;
            width=encoding==AudioFormat.ENCODING_PCM_FLOAT || encoding==22 ? 4 : encoding==21 ? 3 : encoding==AudioFormat.ENCODING_PCM_16BIT ? 2 : encoding==AudioFormat.ENCODING_PCM_8BIT ? 1 : 0;
            if(width==0 || channels<1 || channels>32 || rate<8000 || rate>384000) throw new IOException("Unsupported decoded audio format");
        }
        void accept(ByteBuffer b) throws IOException {
            if(b.remaining()%(width*channels)!=0) throw new IOException("Incomplete audio frame");
            while(b.remaining()>=width*channels) {
                double mono=0;
                for(int c=0;c<channels;c++) {
                    double value=encoding==AudioFormat.ENCODING_PCM_FLOAT ? b.getFloat() : width==4 ? b.getInt()/2147483648.0 : width==3 ? ((b.get()&255)|((b.get()&255)<<8)|(b.get()<<16))/8388608.0 : width==2 ? b.getShort()/32768.0 : ((b.get()&255)-128)/128.0;
                    mono+=Double.isFinite(value)?value:0;
                }
                mono/=channels; int remaining=16000;
                while(remaining>0) {
                    int take=Math.min(remaining,rate-filled);sum+=mono*take;filled+=take;remaining-=take;
                    if(filled==rate) {
                        int sample=Float.floatToIntBits((float)Math.max(-1,Math.min(1,sum/rate)));
                        output.write(sample);output.write(sample>>>8);output.write(sample>>>16);output.write(sample>>>24);sum=0;filled=0;
                    }
                }
            }
        }
    }
}
