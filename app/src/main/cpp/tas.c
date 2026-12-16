// Minimal libretro frontend for N64 TAS. Core (Mupen64Plus-Next GLES3)
// is dlopen'ed and renders via hardware rendering into our EGL pbuffer FBO;
// frames are read back with glReadPixels for display / video export.
#include <jni.h>
#include <dlfcn.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <stdbool.h>
#include <stdarg.h>
#include <stdio.h>
#include <android/log.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#define LOG(...) __android_log_print(ANDROID_LOG_INFO,"n64tas",__VA_ARGS__)
typedef bool (*env_fn)(unsigned, void*);
typedef void (*video_fn)(const void*, unsigned, unsigned, size_t);
typedef void (*audio_fn)(int16_t,int16_t);
typedef size_t (*audio_batch_fn)(const int16_t*, size_t);
typedef void (*poll_fn)(void);
typedef int16_t (*state_fn)(unsigned,unsigned,unsigned,unsigned);
typedef void (*ctx_reset_fn)(void);
typedef uintptr_t (*get_fb_fn)(void);
typedef void* (*get_proc_fn)(const char*);
struct game_info { const char *path; const void *data; size_t size; const char *meta; };
struct variable { const char *key; const char *value; };
struct log_iface { void *log; };
struct hw_render {
    unsigned context_type;
    ctx_reset_fn context_reset;
    get_fb_fn get_current_framebuffer;
    get_proc_fn get_proc_address;
    bool depth; bool stencil; bool bottom_left_origin;
    unsigned version_major; unsigned version_minor;
    bool cache_context;
    ctx_reset_fn context_destroy;
    bool debug_context;
};
static void *core=NULL;
static void (*p_set_env)(env_fn); static void (*p_set_video)(video_fn);
static void (*p_set_audio)(audio_fn); static void (*p_set_audio_batch)(audio_batch_fn);
static void (*p_set_poll)(poll_fn); static void (*p_set_state)(state_fn);
static void (*p_init)(void); static void (*p_deinit)(void);
static bool (*p_load)(const struct game_info*); static void (*p_unload)(void);
static void (*p_run)(void); static void (*p_reset)(void);
static size_t (*p_ser_size)(void); static bool (*p_serialize)(void*,size_t);
static bool (*p_unserialize)(const void*,size_t);
static void* (*p_mem_data)(unsigned); static size_t (*p_mem_size)(unsigned);
static void (*p_set_port)(unsigned,unsigned);
struct av_info { struct { unsigned base_width,base_height,max_width,max_height; float aspect_ratio; } geometry;
                 struct { double fps; double sample_rate; } timing; };
static void (*p_av_info)(struct av_info*);
// Movie input: 14 N64 buttons (A B Z Start L R C^ Cv C< C> D^ Dv D< D) + stick -128..127 (Y up+)
static int buttons=0, stick_x=0, stick_y=0;
// N64 bit -> RetroPad id (Mupen64Plus-Next: B=A,Y=B,L2=Z,Select=L,R2=R,X=C^,A=Cv,L=C<,R=C>)
static const int retro_id[14]={0,1,12,3,2,13,9,8,10,11,4,5,6,7};
static int pixel_format=1;
static int fb_w=320, fb_h=240;
static uint32_t *fb=NULL; static int fb_cap=0;
static char sysdir[512]="/data/local/tmp";
static char last_error[256]="";
static bool core_initialized=false, game_loaded=false, software_mode=false;
static long frames_run=0;
static void *rom_buf=NULL;
#define HW_W 640
#define HW_H 480
static EGLDisplay egl_dpy=EGL_NO_DISPLAY;
static EGLContext egl_ctx=EGL_NO_CONTEXT;
static EGLSurface egl_surf=EGL_NO_SURFACE;
static GLuint hw_fbo=0, hw_tex=0, hw_depth=0;
static bool hw_bottom_left=true;
static bool egl_setup(void){
    if(egl_ctx!=EGL_NO_CONTEXT) return true;
    egl_dpy=eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if(egl_dpy==EGL_NO_DISPLAY){ snprintf(last_error,sizeof last_error,"eglGetDisplay failed"); return false; }
    if(!eglInitialize(egl_dpy,NULL,NULL)){ snprintf(last_error,sizeof last_error,"eglInitialize failed"); return false; }
    eglBindAPI(EGL_OPENGL_ES_API);
    const EGLint cfg_attrs[]={EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,
        EGL_DEPTH_SIZE,24,EGL_STENCIL_SIZE,8,EGL_NONE};
    EGLConfig cfg; EGLint n=0;
    if(!eglChooseConfig(egl_dpy,cfg_attrs,&cfg,1,&n)||n<1){
        snprintf(last_error,sizeof last_error,"eglChooseConfig failed"); return false; }
    const EGLint surf_attrs[]={EGL_WIDTH,HW_W,EGL_HEIGHT,HW_H,EGL_NONE};
    egl_surf=eglCreatePbufferSurface(egl_dpy,cfg,surf_attrs);
    const EGLint ctx_attrs[]={EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE};
    egl_ctx=eglCreateContext(egl_dpy,cfg,EGL_NO_CONTEXT,ctx_attrs);
    if(egl_surf==EGL_NO_SURFACE||egl_ctx==EGL_NO_CONTEXT){
        snprintf(last_error,sizeof last_error,"eglCreateContext/Surface failed"); return false; }
    return true;
}
static bool egl_make_current(void){
    if(!egl_setup()) return false;
    if(eglGetCurrentContext()==egl_ctx) return true;
    if(!eglMakeCurrent(egl_dpy,egl_surf,egl_surf,egl_ctx)){
        snprintf(last_error,sizeof last_error,"eglMakeCurrent failed"); return false; }
    return true;
}
static void hw_ensure_fbo(void){
    if(hw_fbo) return;
    glGenFramebuffers(1,&hw_fbo);
    glGenTextures(1,&hw_tex);
    glBindTexture(GL_TEXTURE_2D,hw_tex);
    glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,HW_W,HW_H,0,GL_RGBA,GL_UNSIGNED_BYTE,NULL);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
    glGenRenderbuffers(1,&hw_depth);
    glBindRenderbuffer(GL_RENDERBUFFER,hw_depth);
    glRenderbufferStorage(GL_RENDERBUFFER,GL_DEPTH24_STENCIL8,HW_W,HW_H);
    glBindFramebuffer(GL_FRAMEBUFFER,hw_fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,hw_tex,0);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER,GL_DEPTH_STENCIL_ATTACHMENT,GL_RENDERBUFFER,hw_depth);
    glBindFramebuffer(GL_FRAMEBUFFER,0);
}
static uintptr_t hw_get_fb(void){ hw_ensure_fbo(); return (uintptr_t)hw_fbo; }
static void* hw_get_proc(const char*sym){ return (void*)eglGetProcAddress(sym); }
static void core_log(int level,const char*fmt,...){
    char buf[512]; va_list ap; va_start(ap,fmt);
    vsnprintf(buf,sizeof buf,fmt,ap); va_end(ap);
    __android_log_print(level<=1?ANDROID_LOG_ERROR:ANDROID_LOG_INFO,"n64tas-core","%s",buf);
}
static const char* core_option(const char*key){
    if(!strcmp(key,"mupen64plus-rdp-plugin")) return software_mode?"angrylion":"gliden64";
    if(!strcmp(key,"mupen64plus-rsp-plugin")) return software_mode?"cxd4":"hle";
    if(!strcmp(key,"mupen64plus-cpucore")) return software_mode?"cached_interpreter":"dynamic_recompiler";
    if(!strcmp(key,"mupen64plus-43screensize")) return "320x240";
    if(!strcmp(key,"mupen64plus-169screensize")) return "640x360";
    if(!strcmp(key,"mupen64plus-EnableFBEmulation")) return "True";
    if(!strcmp(key,"mupen64plus-EnableCopyColorToRDRAM")) return "Off";
    if(!strcmp(key,"mupen64plus-EnableCopyDepthToRDRAM")) return "Off";
    if(!strcmp(key,"mupen64plus-EnableCopyColorFromRDRAM")) return "Off";
    if(!strcmp(key,"mupen64plus-EnableNativeResTexrects")) return "False";
    if(!strcmp(key,"mupen64plus-ThreadedRenderer")) return "False";
    if(!strcmp(key,"mupen64plus-CountPerOp")) return "1";
    if(!strcmp(key,"mupen64plus-CountPerScanline")) return "0";
    if(!strcmp(key,"mupen64plus-UseNativeResolutionFactor")) return "1";
    if(!strcmp(key,"mupen64plus-Framerate")) return "Original";
    if(!strcmp(key,"mupen64plus-astick-deadzone")) return "0";
    if(!strcmp(key,"mupen64plus-astick-sensitivity")) return "100";
    return NULL;
}
// Environment callback: ONLY answer true for commands we fully implement.
// Returning true for GET_* commands without filling the struct makes the
// core dereference uninitialised data -> segfault on ROM load (v0.3 bug).
static bool env_cb(unsigned cmd, void *data){
    switch(cmd){
        case 1: return true; // SET_ROTATION (ignored)
        case 2: *(bool*)data=false; return true; // GET_OVERSCAN
        case 3: *(bool*)data=true; return true; // GET_CAN_DUPE
        case 6: { struct { const char*msg; unsigned frames; } *m=data;
            if(m && m->msg) LOG("core: %s",m->msg); return true; } // SET_MESSAGE
        case 7: LOG("core requested shutdown"); return true; // SHUTDOWN
        case 8: return true; // SET_PERFORMANCE_LEVEL (ignored)
        case 9: case 30: case 31: // system / core assets / save directory
            *(const char**)data=sysdir; return true;
        case 10: pixel_format=*(int*)data; return true; // SET_PIXEL_FORMAT
        case 11: return true; // SET_INPUT_DESCRIPTORS (ignored)
        case 14: { struct hw_render*hw=(struct hw_render*)data; // SET_HW_RENDER
            if(hw->context_type!=4 && hw->context_type!=5 && hw->context_type!=2){
                LOG("unsupported HW context %u",hw->context_type); return false; }
            hw_bottom_left=hw->bottom_left_origin;
            hw->get_current_framebuffer=hw_get_fb;
            hw->get_proc_address=hw_get_proc;
            if(!egl_make_current()) return false;
            hw_ensure_fbo();
            if(hw->context_reset) hw->context_reset();
            return true; }
        case 15: { struct variable*v=(struct variable*)data; // GET_VARIABLE
            v->value=core_option(v->key); return v->value!=NULL; }
        case 16: return true; // SET_VARIABLES (we answer via GET_VARIABLE)
        case 17: *(bool*)data=false; return true; // GET_VARIABLE_UPDATE
        case 18: return true; // SET_SUPPORT_NO_GAME (ignored)
        case 24: *(uint64_t*)data=(1ULL<<1)|(1ULL<<5); return true; // input caps: joypad+analog
        case 27: ((struct log_iface*)data)->log=(void*)core_log; return true;
        case 32: return true; // SET_SYSTEM_AV_INFO (ignored)
        case 35: return true; // SET_CONTROLLER_INFO (ignored)
        case 37: return true; // SET_GEOMETRY (ignored, video_cb gets real size)
        case 38: *(const char**)data="Frozi"; return true; // GET_USERNAME
        case 39: *(unsigned*)data=0; return true; // GET_LANGUAGE (English)
        case 42: return true; // SET_SUPPORT_ACHIEVEMENTS (ignored)
        case 44: return true; // SET_SERIALIZATION_QUIRKS (core writes quirks)
        case 45: return true; // SET_HW_SHARED_CONTEXT (ignored)
        case 48: *(int*)data=1|2; return true; // GET_AUDIO_VIDEO_ENABLE
        case 50: *(bool*)data=false; return true; // GET_FASTFORWARDING
        case 51: *(float*)data=60.0f; return true; // GET_TARGET_REFRESH_RATE
        case 53: *(unsigned*)data=0; return true; // core options version 0 -> GET_VARIABLE
        case 57: *(unsigned*)data=4; return true; // GET_PREFERRED_HW_RENDER: GLES3
        case 62: *(unsigned*)data=1; return true; // GET_INPUT_MAX_USERS
        case 64: return true; // SET_MINIMUM_AUDIO_LATENCY (ignored)
        default: return false; // everything else: not implemented, say so
    }
}
static void video_cb(const void*data,unsigned w,unsigned h,size_t pitch){
    if(!w||!h) return;
    if((int)(w*h)>fb_cap){ free(fb); fb_cap=w*h; fb=malloc(fb_cap*4); }
    fb_w=w; fb_h=h;
    if(data==(const void*)-1){
        glBindFramebuffer(GL_FRAMEBUFFER,hw_fbo);
        static uint8_t *px=NULL; static int px_cap=0;
        if((int)(w*h*4)>px_cap){ free(px); px_cap=w*h*4; px=malloc(px_cap); }
        glReadPixels(0,0,w,h,GL_RGBA,GL_UNSIGNED_BYTE,px);
        glBindFramebuffer(GL_FRAMEBUFFER,0);
        for(unsigned y=0;y<h;y++){
            unsigned src_y=hw_bottom_left?(h-1-y):y;
            const uint8_t*row=px+src_y*w*4;
            for(unsigned x=0;x<w;x++)
                fb[y*w+x]=0xFF000000|(row[x*4]<<16)|(row[x*4+1]<<8)|row[x*4+2];
        }
        return;
    }
    if(!data) return;
    for(unsigned y=0;y<h;y++){
        const uint8_t*row=(const uint8_t*)data+y*pitch;
        for(unsigned x=0;x<w;x++){
            uint32_t c=0xFF000000;
            if(pixel_format==1){ uint32_t v=((const uint32_t*)row)[x]; c=0xFF000000|(v&0xFFFFFF); }
            else if(pixel_format==2){ uint16_t v=((const uint16_t*)row)[x];
                c=0xFF000000|(((v>>11)&31)*255/31<<16)|(((v>>5)&63)*255/63<<8)|((v&31)*255/31); }
            else { uint16_t v=((const uint16_t*)row)[x];
                c=0xFF000000|(((v>>10)&31)*255/31<<16)|(((v>>5)&31)*255/31<<8)|((v&31)*255/31); }
            fb[y*w+x]=c;
        }
    }
}
#define AUDIO_CAP (48000*2*2)
static int16_t audio_buf[AUDIO_CAP];
static int audio_head=0, audio_len=0;
static void audio_push(const int16_t*d,int samples){
    for(int i=0;i<samples;i++){
        if(audio_len<AUDIO_CAP){ audio_buf[(audio_head+audio_len)%AUDIO_CAP]=d[i]; audio_len++; }
        else { audio_buf[audio_head]=d[i]; audio_head=(audio_head+1)%AUDIO_CAP; }
    }
}
static void audio_cb(int16_t l,int16_t r){ int16_t s[2]={l,r}; audio_push(s,2); }
static size_t audio_batch_cb(const int16_t*d,size_t f){ audio_push(d,(int)f*2); return f; }
static void poll_cb(void){}
static int16_t state_cb(unsigned port,unsigned device,unsigned index,unsigned id){
    if(port!=0) return 0;
    if(device==1){
        for(int b=0;b<14;b++) if(retro_id[b]==(int)id) return (buttons>>b)&1;
        return 0;
    }
    if(device==5 && index==0){
        int v=(id==0)?stick_x:-stick_y; // libretro Y down+, movie Y up+
        int r=v*257; if(r>32767)r=32767; if(r<-32768)r=-32768;
        return (int16_t)r;
    }
    return 0;
}
JNIEXPORT jstring JNICALL Java_de_frozican_n64tas_Native_lastError(JNIEnv*env,jobject thiz){
    return (*env)->NewStringUTF(env,last_error);
}
JNIEXPORT jboolean JNICALL Java_de_frozican_n64tas_Native_init(JNIEnv*env,jobject thiz,jstring corePath,jstring romPath,jstring dir,jboolean software){
    const char*cp=(*env)->GetStringUTFChars(env,corePath,NULL);
    const char*rp=(*env)->GetStringUTFChars(env,romPath,NULL);
    const char*dp=(*env)->GetStringUTFChars(env,dir,NULL);
    strncpy(sysdir,dp,sizeof sysdir-1); sysdir[sizeof sysdir-1]=0;
    software_mode=(software==JNI_TRUE);
    last_error[0]=0;
    if(!egl_make_current()) goto fail;
    // Clean unload/reinit so loading a second ROM cannot crash on stale state.
    if(game_loaded && p_unload){ p_unload(); game_loaded=false; }
    if(core_initialized && p_deinit){ p_deinit(); core_initialized=false; }
    free(rom_buf); rom_buf=NULL;
    if(!core){
        core=dlopen(cp,RTLD_NOW|RTLD_LOCAL);
        if(!core){ snprintf(last_error,sizeof last_error,"dlopen: %s",dlerror()); goto fail; }
        p_set_env=dlsym(core,"retro_set_environment");
        p_set_video=dlsym(core,"retro_set_video_refresh");
        p_set_audio=dlsym(core,"retro_set_audio_sample");
        p_set_audio_batch=dlsym(core,"retro_set_audio_sample_batch");
        p_set_poll=dlsym(core,"retro_set_input_poll");
        p_set_state=dlsym(core,"retro_set_input_state");
        p_init=dlsym(core,"retro_init"); p_deinit=dlsym(core,"retro_deinit");
        p_load=dlsym(core,"retro_load_game"); p_unload=dlsym(core,"retro_unload_game");
        p_run=dlsym(core,"retro_run"); p_reset=dlsym(core,"retro_reset");
        p_ser_size=dlsym(core,"retro_serialize_size"); p_serialize=dlsym(core,"retro_serialize");
        p_unserialize=dlsym(core,"retro_unserialize");
        p_mem_data=dlsym(core,"retro_get_memory_data"); p_mem_size=dlsym(core,"retro_get_memory_size");
        p_set_port=dlsym(core,"retro_set_controller_port_device");
        p_av_info=dlsym(core,"retro_get_system_av_info");
        if(!p_set_env||!p_set_video||!p_init||!p_load||!p_run){
            snprintf(last_error,sizeof last_error,"core symbols missing"); goto fail; }
    }
    p_set_env(env_cb); p_set_video(video_cb); p_set_audio(audio_cb);
    p_set_audio_batch(audio_batch_cb); p_set_poll(poll_cb); p_set_state(state_cb);
    p_init(); core_initialized=true;
    FILE*f=fopen(rp,"rb");
    if(!f){ snprintf(last_error,sizeof last_error,"cannot open ROM file"); goto fail; }
    fseek(f,0,SEEK_END); long sz=ftell(f); fseek(f,0,SEEK_SET);
    if(sz<1024*1024){ fclose(f);
        snprintf(last_error,sizeof last_error,"ROM too small (%ld bytes), not an N64 ROM?",sz); goto fail; }
    rom_buf=malloc(sz);
    if(!rom_buf || fread(rom_buf,1,sz,f)!=(size_t)sz){ fclose(f);
        snprintf(last_error,sizeof last_error,"cannot read ROM file"); goto fail; }
    fclose(f);
    // Kotlin normalises every ROM to big-endian z64; verify the magic here.
    const uint8_t*h=(const uint8_t*)rom_buf;
    if(!(h[0]==0x80&&h[1]==0x37&&h[2]==0x12&&h[3]==0x40)){
        snprintf(last_error,sizeof last_error,
            "bad ROM header %02X %02X %02X %02X (expected z64 80 37 12 40)",
            h[0],h[1],h[2],h[3]); goto fail; }
    struct game_info gi={rp,rom_buf,(size_t)sz,NULL};
    audio_head=0; audio_len=0; frames_run=0;
    bool ok=p_load(&gi);
    if(!ok){ snprintf(last_error,sizeof last_error,
        "retro_load_game failed (try Safe/Software mode in the menu)"); goto fail; }
    game_loaded=true;
    if(p_set_port) p_set_port(0,1); // RETRO_DEVICE_JOYPAD
    (*env)->ReleaseStringUTFChars(env,corePath,cp);
    (*env)->ReleaseStringUTFChars(env,romPath,rp);
    (*env)->ReleaseStringUTFChars(env,dir,dp);
    LOG("loaded %s (software=%d)",rp,(int)software_mode);
    return JNI_TRUE;
fail:
    if(game_loaded && p_unload){ p_unload(); game_loaded=false; }
    (*env)->ReleaseStringUTFChars(env,corePath,cp);
    (*env)->ReleaseStringUTFChars(env,romPath,rp);
    (*env)->ReleaseStringUTFChars(env,dir,dp);
    return JNI_FALSE;
}
JNIEXPORT void JNICALL Java_de_frozican_n64tas_Native_runFrame(JNIEnv*env,jobject thiz,jint btn,jint sx,jint sy){
    buttons=btn; stick_x=sx; stick_y=sy;
    if(!game_loaded || !egl_make_current()) return;
    if(p_run){ p_run(); frames_run++; }
}
JNIEXPORT void JNICALL Java_de_frozican_n64tas_Native_reset(JNIEnv*env,jobject thiz){
    if(game_loaded && egl_make_current() && p_reset){ p_reset(); frames_run++; }
}
JNIEXPORT jint JNICALL Java_de_frozican_n64tas_Native_audioRate(JNIEnv*env,jobject thiz){
    if(!p_av_info) return 44100;
    struct av_info av; memset(&av,0,sizeof av); p_av_info(&av);
    int r=(int)(av.timing.sample_rate+0.5);
    return r>0?r:44100;
}
JNIEXPORT jshortArray JNICALL Java_de_frozican_n64tas_Native_getAudio(JNIEnv*env,jobject thiz){
    jshortArray a=(*env)->NewShortArray(env,audio_len);
    if(audio_len>0){
        int first=AUDIO_CAP-audio_head; if(first>audio_len)first=audio_len;
        (*env)->SetShortArrayRegion(env,a,0,first,(jshort*)(audio_buf+audio_head));
        if(audio_len>first) (*env)->SetShortArrayRegion(env,a,first,audio_len-first,(jshort*)audio_buf);
    }
    audio_head=0; audio_len=0;
    return a;
}
JNIEXPORT jintArray JNICALL Java_de_frozican_n64tas_Native_frameInfo(JNIEnv*env,jobject thiz){
    jintArray a=(*env)->NewIntArray(env,2); jint v[2]={fb_w,fb_h};
    (*env)->SetIntArrayRegion(env,a,0,2,v); return a;
}
JNIEXPORT jintArray JNICALL Java_de_frozican_n64tas_Native_getFrame(JNIEnv*env,jobject thiz){
    if(!fb) return (*env)->NewIntArray(env,0);
    jintArray a=(*env)->NewIntArray(env,fb_w*fb_h);
    (*env)->SetIntArrayRegion(env,a,0,fb_w*fb_h,(jint*)fb); return a;
}
JNIEXPORT jbyteArray JNICALL Java_de_frozican_n64tas_Native_serialize(JNIEnv*env,jobject thiz){
    // Never serialize before the first frame ran: Mupen64Plus-Next can
    // crash serialising a freshly loaded, never-run game (v0.3 bug).
    if(!game_loaded||frames_run<1){ snprintf(last_error,sizeof last_error,"serialize before first frame"); return NULL; }
    if(!p_ser_size||!egl_make_current()) return NULL; size_t sz=p_ser_size(); if(!sz) return NULL;
    void*buf=malloc(sz); if(!p_serialize(buf,sz)){free(buf);
        snprintf(last_error,sizeof last_error,"retro_serialize failed"); return NULL;}
    jbyteArray a=(*env)->NewByteArray(env,sz);
    (*env)->SetByteArrayRegion(env,a,0,sz,buf); free(buf); return a;
}
JNIEXPORT jboolean JNICALL Java_de_frozican_n64tas_Native_unserialize(JNIEnv*env,jobject thiz,jbyteArray data){
    if(!game_loaded||!p_unserialize||!data||!egl_make_current()) return JNI_FALSE;
    jsize sz=(*env)->GetArrayLength(env,data);
    if(p_ser_size && (size_t)sz!=p_ser_size()){
        snprintf(last_error,sizeof last_error,"savestate size %d != core size %zu",sz,p_ser_size());
        return JNI_FALSE; }
    void*buf=malloc(sz); (*env)->GetByteArrayRegion(env,data,0,sz,buf);
    bool ok=p_unserialize(buf,sz); free(buf); return ok?JNI_TRUE:JNI_FALSE;
}
JNIEXPORT jbyteArray JNICALL Java_de_frozican_n64tas_Native_readRam(JNIEnv*env,jobject thiz,jint addr,jint len){
    if(!p_mem_data) return NULL;
    uint8_t*mem=p_mem_data(2); size_t msz=p_mem_size?p_mem_size(2):0;
    if(!mem||addr<0||(size_t)(addr+len)>msz) return NULL;
    jbyteArray a=(*env)->NewByteArray(env,len);
    (*env)->SetByteArrayRegion(env,a,0,len,(jbyte*)(mem+addr)); return a;
}
JNIEXPORT jint JNICALL Java_de_frozican_n64tas_Native_ramSize(JNIEnv*env,jobject thiz){
    return p_mem_size?(jint)p_mem_size(2):0;
}
