#include <jni.h>
#include <whisper.h>
#include <atomic>
#include <fstream>
#include <vector>
#include <string>
#include <algorithm>
#include <cmath>
#include <iomanip>
#include <sstream>
#include <stdexcept>

static std::atomic<bool> cancelled{false};
static std::atomic<int> percent{0};
extern "C" JNIEXPORT void JNICALL Java_com_shosho_videodownloader_SpeechNative_reset(JNIEnv*, jclass) { cancelled=false; percent=0; }
extern "C" JNIEXPORT void JNICALL Java_com_shosho_videodownloader_SpeechNative_cancel(JNIEnv*, jclass) { cancelled=true; }
extern "C" JNIEXPORT jint JNICALL Java_com_shosho_videodownloader_SpeechNative_progress(JNIEnv*, jclass) { return percent.load(); }
struct ProgressState { int64_t offset, count, total; };
static void report_progress(whisper_context*, whisper_state*, int value, void* data) {
    auto* p=static_cast<ProgressState*>(data); percent=static_cast<int>((p->offset+p->count*value/100)*100/p->total);
}
static bool abort_inference(void*) { return cancelled.load(); }
static std::string stamp(int64_t ms) {
    std::ostringstream s; s << std::setfill('0') << std::setw(2) << ms/3600000 << ":" << std::setw(2) << ms/60000%60 << ":" << std::setw(2) << ms/1000%60 << "," << std::setw(3) << ms%1000; return s.str();
}
static std::string utf(JNIEnv* env, jstring value) {
    const char* p=env->GetStringUTFChars(value,nullptr); if(!p) throw std::runtime_error("Invalid file path");
    std::string s(p); env->ReleaseStringUTFChars(value,p); return s;
}
extern "C" JNIEXPORT void JNICALL Java_com_shosho_videodownloader_SpeechNative_transcribe(JNIEnv* env,jclass,jstring model,jstring audio,jstring target) {
    whisper_context* ctx=nullptr;
    try {
        auto modelPath=utf(env,model), audioPath=utf(env,audio), outputPath=utf(env,target);
        if(cancelled) throw std::runtime_error("Cancelled");
        auto cp=whisper_context_default_params(); cp.use_gpu=false;
        ctx=whisper_init_from_file_with_params(modelPath.c_str(),cp);
        if(!ctx) throw std::runtime_error("Could not load speech model. Try Standard or download the model again.");
        std::ifstream input(audioPath,std::ios::binary|std::ios::ate);
        if(!input) throw std::runtime_error("Could not open decoded audio");
        const int64_t total=static_cast<int64_t>(input.tellg())/4; input.seekg(0);
        if(total==0) throw std::runtime_error("This file contains no audio");
        std::ofstream txt(outputPath+".txt"), srt(outputPath+".srt");
        if(!txt || !srt) throw std::runtime_error("Could not create transcript");
        // Bound memory even for two-hour recordings. Prefer quiet boundaries near
        // each minute so words are not cut in half. Every sample is processed once.
        const int64_t maximum=60*16000;
        int cue=0; int64_t offset=0;
        while(offset<total) {
            if(cancelled) throw std::runtime_error("Cancelled");
            int count=static_cast<int>(std::min(maximum,total-offset));
            std::vector<float> samples(count);
            input.seekg(offset*4); input.read(reinterpret_cast<char*>(samples.data()),count*4);
            if(input.gcount()!=count*4) throw std::runtime_error("Could not read decoded audio");
            if(offset+count<total) {
                double lowest=1e30; int boundary=count;
                for(int j=50*16000;j+1600<count;j+=1600) {
                    double energy=0; for(int k=j;k<j+1600;k++) energy+=samples[k]*samples[k];
                    if(energy<lowest) { lowest=energy; boundary=j+800; }
                }
                count=boundary; samples.resize(count);
            }
            double peak=0; for(float x:samples) peak=std::max(peak,std::abs(static_cast<double>(x)));
            if(peak>0.0001) {
                auto p=whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
                p.n_threads=4; p.language="en"; p.translate=false; p.no_context=true;
                p.print_progress=false; p.print_realtime=false; p.print_timestamps=false;
                p.suppress_nst=true; p.abort_callback=abort_inference;
                ProgressState progressState{offset,count,total};
                p.progress_callback=report_progress; p.progress_callback_user_data=&progressState;
                int code=whisper_full(ctx,p,samples.data(),count);
                if(cancelled) throw std::runtime_error("Cancelled");
                if(code!=0) throw std::runtime_error("Whisper could not transcribe this audio");
                for(int i=0;i<whisper_full_n_segments(ctx);i++) {
                    std::string words=whisper_full_get_segment_text(ctx,i);
                    const auto first=words.find_first_not_of(" \r\n\t"); if(first==std::string::npos) continue;
                    words=words.substr(first,words.find_last_not_of(" \r\n\t")-first+1);
                    auto begin=offset/16+whisper_full_get_segment_t0(ctx,i)*10;
                    auto end=std::min((offset+count)/16,offset/16+whisper_full_get_segment_t1(ctx,i)*10);
                    if(end<=begin) continue;
                    txt<<words<<"\n"; srt<<++cue<<"\n"<<stamp(begin)<<" --> "<<stamp(end)<<"\n"<<words<<"\n\n";
                }
            }
            offset+=count; percent=static_cast<int>(offset*100/total);
            txt.flush(); srt.flush(); if(!txt || !srt) throw std::runtime_error("Not enough space to save transcript");
        }
        whisper_free(ctx);
    } catch(const std::exception& e) {
        if(ctx) whisper_free(ctx);
        env->ThrowNew(env->FindClass("java/io/IOException"),e.what());
    } catch(...) {
        if(ctx) whisper_free(ctx);
        env->ThrowNew(env->FindClass("java/io/IOException"),"Speech engine failed");
    }
}
