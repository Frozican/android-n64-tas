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
#include <sys/stat.h>
#include <unistd.h>
#include <time.h>
#include <signal.h>
#include <fcntl.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
static void flog(const char*fmt,...);
#define LOG(...) flog(__VA_ARGS__)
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
static char savedir[640]="/data/local/tmp";
static char last_error[512]="";
static int log_fd=-1;
static void flog(const char*fmt,...){
    char buf[1200]; va_list ap; va_start(ap,fmt);
    int n=vsnprintf(buf,sizeof buf-2,fmt,ap); va_end(ap);
    if(n<0) return; if(n>(int)sizeof buf-2) n=sizeof buf-2;
    buf[n++]='\n'; buf[n]=0;
    __android_log_print(ANDROID_LOG_INFO,"n64tas","%s",buf);
    // v0.8: raw write()+fsync, no stdio buffering. In v0.7 NO native
    // line reached the log at all, so stdio is out of the picture.
    if(log_fd>=0){ ssize_t w=write(log_fd,buf,n); (void)w; fsync(log_fd); }
}
// Durable step marker: UI reads this after core death even if log fails.
static void write_step(const char*step){
    char path[700]; snprintf(path,sizeof path,"%s/last_step.txt",sysdir);
    int fd=open(path,O_WRONLY|O_CREAT|O_TRUNC,0666);
    if(fd>=0){ ssize_t w=write(fd,step,strlen(step)); (void)w; fsync(fd); close(fd); }
    flog("STEP %s",step);
}

// Native crash handler: write the fatal signal to the log file with
// async-signal-safe write(), fsync, then re-raise so the process dies
// normally (the UI process survives and shows this log).
static int crash_log_fd=-1;
static void crash_handler(int sig,siginfo_t*info,void*uc){
    (void)uc;
    if(crash_log_fd>=0){
        char buf[256]; int n=0;
        const char*pre="FATAL native crash signal=";
        while(pre[n]){ buf[n]=pre[n]; n++; }
        buf[n++]='0'+(sig/10)%10; buf[n++]='0'+sig%10;
        const char*mid=" addr=0x"; int i=0; while(mid[i]) buf[n++]=mid[i++];
        uintptr_t a=(uintptr_t)(info?info->si_addr:NULL);
        for(int sh=60;sh>=0;sh-=4){ int d=(a>>sh)&0xF; buf[n++]=d<10?'0'+d:'a'+d-10; }
        buf[n++]='\n';
        ssize_t w=write(crash_log_fd,buf,n); (void)w;
        fsync(crash_log_fd);
    }
    signal(sig,SIG_DFL);
    raise(sig);
    _exit(128+sig);
}
static void install_crash_handler(const char*path){
    if(crash_log_fd>=0) close(crash_log_fd);
    crash_log_fd=open(path,O_WRONLY|O_APPEND|O_CREAT,0666);
    struct sigaction sa; memset(&sa,0,sizeof sa);
    sa.sa_sigaction=crash_handler; sa.sa_flags=SA_SIGINFO;
    sigemptyset(&sa.sa_mask);
    // v0.9: ONLY the classic fatal signals. No SIGSYS handler: SIGSYS
    // is how Android's seccomp filter reports a blocked syscall, and
    // catching/re-raising it turned a blocked call into a process
    // death loop. No SIGTRAP/SIGSTKFLT either (debugger/runtime use).
    sigaction(SIGSEGV,&sa,NULL); sigaction(SIGABRT,&sa,NULL);
    sigaction(SIGBUS,&sa,NULL);  sigaction(SIGILL,&sa,NULL);
    sigaction(SIGFPE,&sa,NULL);
}
static void log_open(void){
    char path[700]; snprintf(path,sizeof path,"%s/n64tas.log",sysdir);
    if(log_fd>=0) close(log_fd);
    log_fd=open(path,O_WRONLY|O_APPEND|O_CREAT,0666);
    // Handler BEFORE anything core-related, and before first log line
    // that could be the last one.
    install_crash_handler(path);
    // v0.9 ROOT CAUSE of the v0.8 death loop: this line used a raw
    // syscall with a hardcoded number, 186. That is gettid on x86_64,
    // but on arm64 (the user's phone) 186 is kexec_load, which
    // Android's app seccomp filter blocks with SIGSYS -> FATAL ->
    // :core died in onCreate before any ROM load, and BIND_AUTO_CREATE
    // restarted it forever. Never use raw syscall numbers; gettid()
    // is a plain bionic wrapper.
    flog("=== N64 TAS v0.11 core log, pid=%d tid=%d log_fd=%d path=%s ===",
        (int)getpid(),(int)gettid(),log_fd,path);
    if(log_fd<0) __android_log_print(ANDROID_LOG_ERROR,"n64tas","cannot open log %s",path);
}
static bool core_initialized=false, game_loaded=false, software_mode=false;
static bool core_is_parallel=false;
static bool audio_enabled=true; // v0.11: audio in both modes (HW default, safe fallback)
static long frames_run=0;
static void *rom_buf=NULL;
#define HW_W 320
#define HW_H 240
static EGLDisplay egl_dpy=EGL_NO_DISPLAY;
static EGLContext egl_ctx=EGL_NO_CONTEXT;
static EGLSurface egl_surf=EGL_NO_SURFACE;
static GLuint hw_fbo=0, hw_tex=0, hw_depth=0;
static bool hw_bottom_left=true;
static int egl_ctx_version=3;
static bool egl_setup(void){
    if(egl_ctx!=EGL_NO_CONTEXT) return true;
    egl_dpy=eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if(egl_dpy==EGL_NO_DISPLAY){ snprintf(last_error,sizeof last_error,"eglGetDisplay failed err=0x%x",eglGetError()); flog("%s",last_error); return false; }
    EGLint major=0,minor=0;
    if(!eglInitialize(egl_dpy,&major,&minor)){ snprintf(last_error,sizeof last_error,"eglInitialize failed err=0x%x",eglGetError()); flog("%s",last_error); return false; }
    const char*ext=eglQueryString(egl_dpy,EGL_EXTENSIONS);
    flog("EGL %d.%d vendor=%s version=%s surfaceless=%d",major,minor,
        eglQueryString(egl_dpy,EGL_VENDOR),eglQueryString(egl_dpy,EGL_VERSION),
        ext&&strstr(ext,"EGL_KHR_surfaceless_context")?1:0);
    eglBindAPI(EGL_OPENGL_ES_API);
    // Fallback chain: our FBO provides depth/stencil, so the EGL config
    // does not need them. Some drivers (Xclipse/Mali) offer no pbuffer
    // config with depth24+stencil8+ES3 -- that must not kill ROM loading.
    static const EGLint cfgs[][13]={
        {EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT,
         EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,EGL_NONE,0,0},
        {EGL_SURFACE_TYPE,EGL_PBUFFER_BIT|EGL_WINDOW_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT,
         EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_NONE,0,0,0},
        {EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT,EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,
         EGL_BLUE_SIZE,8,EGL_NONE,0,0,0,0},
        {EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES2_BIT,
         EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_NONE,0,0,0},
    };
    EGLConfig cfg=NULL; EGLint n=0;
    for(int i=0;i<4;i++){
        if(eglChooseConfig(egl_dpy,cfgs[i],&cfg,1,&n)&&n>=1){ flog("eglChooseConfig variant %d ok",i); break; }
        flog("eglChooseConfig variant %d failed err=0x%x",i,eglGetError()); cfg=NULL;
    }
    if(!cfg){ snprintf(last_error,sizeof last_error,"eglChooseConfig failed err=0x%x",eglGetError()); flog("%s",last_error); return false; }
    const EGLint ctx_attrs[]={EGL_CONTEXT_CLIENT_VERSION,egl_ctx_version,EGL_NONE};
    egl_ctx=eglCreateContext(egl_dpy,cfg,EGL_NO_CONTEXT,ctx_attrs);
    if(egl_ctx==EGL_NO_CONTEXT){
        flog("eglCreateContext v%d failed err=0x%x, retry v3",egl_ctx_version,eglGetError());
        const EGLint ctx3[]={EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE};
        egl_ctx=eglCreateContext(egl_dpy,cfg,EGL_NO_CONTEXT,ctx3);
    }
    if(egl_ctx==EGL_NO_CONTEXT){ snprintf(last_error,sizeof last_error,"eglCreateContext failed err=0x%x",eglGetError()); flog("%s",last_error); return false; }
    // Prefer surfaceless; fall back to a pbuffer.
    if(ext&&strstr(ext,"EGL_KHR_surfaceless_context")){
        if(eglMakeCurrent(egl_dpy,EGL_NO_SURFACE,EGL_NO_SURFACE,egl_ctx)){
            egl_surf=EGL_NO_SURFACE; flog("EGL surfaceless context current");
            flog("GL vendor=%s renderer=%s version=%s",
                glGetString(GL_VENDOR),glGetString(GL_RENDERER),glGetString(GL_VERSION));
            return true;
        }
        flog("surfaceless eglMakeCurrent failed err=0x%x, trying pbuffer",eglGetError());
    }
    const EGLint surf_attrs[]={EGL_WIDTH,HW_W,EGL_HEIGHT,HW_H,EGL_NONE};
    egl_surf=eglCreatePbufferSurface(egl_dpy,cfg,surf_attrs);
    if(egl_surf==EGL_NO_SURFACE){
        const EGLint small[]={EGL_WIDTH,64,EGL_HEIGHT,64,EGL_NONE};
        egl_surf=eglCreatePbufferSurface(egl_dpy,cfg,small);
    }
    if(egl_surf==EGL_NO_SURFACE){ snprintf(last_error,sizeof last_error,"eglCreatePbufferSurface failed err=0x%x",eglGetError()); flog("%s",last_error); return false; }
    if(!eglMakeCurrent(egl_dpy,egl_surf,egl_surf,egl_ctx)){
        snprintf(last_error,sizeof last_error,"eglMakeCurrent failed err=0x%x",eglGetError()); flog("%s",last_error); return false; }
    flog("EGL pbuffer context current");
    flog("GL vendor=%s renderer=%s version=%s",
        glGetString(GL_VENDOR),glGetString(GL_RENDERER),glGetString(GL_VERSION));
    return true;
}
static bool hw_active=false;
static bool egl_make_current(void){
    if(!egl_setup()) return false;
    if(eglGetCurrentContext()==egl_ctx) return true;
    if(!eglMakeCurrent(egl_dpy,egl_surf,egl_surf,egl_ctx)){
        snprintf(last_error,sizeof last_error,"eglMakeCurrent failed err=0x%x",eglGetError());
        flog("%s",last_error); return false; }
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
static void* hw_get_proc(const char*sym){
    void*p=(void*)eglGetProcAddress(sym);
    if(p) return p;
    // eglGetProcAddress only guarantees extension functions; on some
    // drivers (Xclipse/Mali) core GLES symbols return NULL there and the
    // core then calls through null pointers. Fall back to the GLES lib.
    static void*gles=NULL;
    if(!gles){ gles=dlopen("libGLESv3.so",RTLD_NOW|RTLD_LOCAL);
               if(!gles) gles=dlopen("libGLESv2.so",RTLD_NOW|RTLD_LOCAL); }
    if(gles) p=dlsym(gles,sym);
    if(!p) p=dlsym(RTLD_DEFAULT,sym);
    if(!p) flog("get_proc_address: %s NOT FOUND",sym);
    return p;
}
static void core_log(int level,const char*fmt,...){
    char buf[512]; va_list ap; va_start(ap,fmt);
    vsnprintf(buf,sizeof buf,fmt,ap); va_end(ap);
    flog("[core %d] %s",level,buf);
}
static const char* core_option(const char*key){
    const char*v=NULL;
    if(core_is_parallel){
        if(!strcmp(key,"parallel-n64-gfxplugin")) v=software_mode?"angrylion":"gliden64";
        else if(!strcmp(key,"parallel-n64-rspplugin")) v=software_mode?"cxd4":"hle";
        else if(!strcmp(key,"parallel-n64-cpucore")) v=software_mode?"cached_interpreter":"dynamic_recompiler";
        else if(!strcmp(key,"parallel-n64-screensize")) v="320x240";
        else if(!strcmp(key,"parallel-n64-angrylion-multithread")) v="all threads";
        else if(!strcmp(key,"parallel-n64-angrylion-sync")) v="Low";
        else if(!strcmp(key,"parallel-n64-pak1")) v="none";
        else if(!strcmp(key,"parallel-n64-pak2")) v="none";
        else if(!strcmp(key,"parallel-n64-pak3")) v="none";
        else if(!strcmp(key,"parallel-n64-pak4")) v="none";
        else if(!strcmp(key,"parallel-n64-astick-deadzone")) v="0";
        else if(!strcmp(key,"parallel-n64-astick-sensitivity")) v="100";
        if(frames_run<2) flog("option %s = %s",key,v?v:"(core default)"); // no fsync logging in hot path
        return v;
    }
    if(!strcmp(key,"mupen64plus-rdp-plugin")) v=software_mode?"angrylion":"gliden64";
    else if(!strcmp(key,"mupen64plus-rsp-plugin")) v=software_mode?"cxd4":"hle";
    else if(!strcmp(key,"mupen64plus-cpucore")) v=software_mode?"cached_interpreter":"dynamic_recompiler"; // v0.11: HW dynarec default; safe=cached interp (pure was slideshow)
    else if(!strcmp(key,"mupen64plus-43screensize")) v="320x240";
    else if(!strcmp(key,"mupen64plus-169screensize")) v="640x360";
    else if(!strcmp(key,"mupen64plus-EnableFBEmulation")) v="True";
    else if(!strcmp(key,"mupen64plus-EnableCopyColorToRDRAM")) v="Off";
    else if(!strcmp(key,"mupen64plus-EnableCopyDepthToRDRAM")) v="Off";
    else if(!strcmp(key,"mupen64plus-EnableCopyColorFromRDRAM")) v="False";
    else if(!strcmp(key,"mupen64plus-EnableNativeResTexrects")) v="Disabled";
    else if(!strcmp(key,"mupen64plus-ThreadedRenderer")) v="False";
    // CountPerOp: use ROM-database default (forcing 1 burned CPU)
    else if(!strcmp(key,"mupen64plus-CountPerScanline")) v="0";
    else if(!strcmp(key,"mupen64plus-EnableNativeResFactor")) v="1";
    else if(!strcmp(key,"mupen64plus-Framerate")) v="Original";
    else if(!strcmp(key,"mupen64plus-astick-deadzone")) v="0";
    else if(!strcmp(key,"mupen64plus-astick-sensitivity")) v="100";
    else if(!strcmp(key,"mupen64plus-angrylion-multithread")) v="all threads";
    else if(!strcmp(key,"mupen64plus-angrylion-sync")) v="Low";
    else if(!strcmp(key,"mupen64plus-angrylion-overscan")) v="enabled";
    else if(!strcmp(key,"mupen64plus-pak1")) v="memory";
    else if(!strcmp(key,"mupen64plus-pak2")) v="none";
    else if(!strcmp(key,"mupen64plus-pak3")) v="none";
    else if(!strcmp(key,"mupen64plus-pak4")) v="none";
    if(frames_run<2) flog("option %s = %s",key,v?v:"(core default)"); // no fsync logging in hot path
    return v;
}
// Environment callback with CORRECT libretro command numbers (v0.5 had
// several wrong: 53 is SET_CORE_OPTIONS not GET_CORE_OPTIONS_VERSION=52,
// 56 is GET_PREFERRED_HW_RENDER, 61 GET_INPUT_MAX_USERS, 63
// SET_MINIMUM_AUDIO_LATENCY, and the EXPERIMENTAL ones need |0x10000).
// Never write into SET_* structs; only fill GET_* outputs.
static ctx_reset_fn hw_context_reset=NULL, hw_context_destroy=NULL;
static bool env_cb(unsigned cmd, void *data){
    // v0.11: cores call env_cb per frame (variable-update/audio-video);
    // flog() fsyncs, so logging every call was a slideshow by itself.
    static int env_logs=0; if(env_logs++<200) flog("env_cb cmd=%u data=%p",cmd,data);
    switch(cmd){
        case 1: return true; // SET_ROTATION
        case 2: *(bool*)data=false; return true; // GET_OVERSCAN
        case 3: *(bool*)data=true; return true; // GET_CAN_DUPE
        case 6: { struct { const char*msg; unsigned frames; } *m=data;
            if(m && m->msg) flog("[core msg] %s",m->msg); return true; } // SET_MESSAGE
        case 7: flog("core requested shutdown"); return true;
        case 8: return true; // SET_PERFORMANCE_LEVEL
        case 9: case 30: *(const char**)data=sysdir; return true; // system/core assets
        case 31: *(const char**)data=savedir; return true; // save directory
        case 10: pixel_format=*(int*)data; flog("pixel_format=%d",pixel_format); return true;
        case 11: return true; // SET_INPUT_DESCRIPTORS
        case 14: { struct hw_render*hw=(struct hw_render*)data; // SET_HW_RENDER
            flog("SET_HW_RENDER type=%u ver=%u.%u depth=%d stencil=%d bottom_left=%d cache=%d",
                hw->context_type,hw->version_major,hw->version_minor,
                hw->depth,hw->stencil,hw->bottom_left_origin,hw->cache_context);
            // 2=OPENGLES2 4=OPENGLES3 5=OPENGLES_VERSION; desktop GL (1/3)
            // and Vulkan (6) cannot be provided by this frontend.
            if(hw->context_type!=4 && hw->context_type!=5 && hw->context_type!=2){
                flog("unsupported HW context %u -> refusing (core should fall back)",hw->context_type);
                snprintf(last_error,sizeof last_error,"core wants HW context %u (not GLES)",hw->context_type);
                return false; }
            egl_ctx_version = hw->context_type==2 ? 2 :
                (hw->version_major>=3 ? (int)hw->version_major : 3);
            hw_bottom_left=hw->bottom_left_origin;
            hw_context_reset=hw->context_reset;
            hw_context_destroy=hw->context_destroy;
            hw->get_current_framebuffer=hw_get_fb;
            hw->get_proc_address=hw_get_proc;
            if(!egl_make_current()) return false;
            hw_ensure_fbo();
            GLenum st=glCheckFramebufferStatus(GL_FRAMEBUFFER);
            flog("hw FBO status=0x%x",st);
            glBindFramebuffer(GL_FRAMEBUFFER,0);
            hw_active=true;
            if(hw_context_reset){ flog("calling context_reset"); hw_context_reset(); flog("context_reset done"); }
            return true; }
        case 15: { struct variable*v=(struct variable*)data; // GET_VARIABLE
            v->value=core_option(v->key);
            return v->value!=NULL; } // unknown option: false, never true+NULL
        case 16: return true; // SET_VARIABLES
        case 17: *(bool*)data=false; return true; // GET_VARIABLE_UPDATE
        case 18: return true; // SET_SUPPORT_NO_GAME
        case 24: *(uint64_t*)data=(1ULL<<1)|(1ULL<<5); return true; // input caps
        case 27: ((struct log_iface*)data)->log=(void*)core_log; return true; // GET_LOG_INTERFACE
        case 32: return true; // SET_SYSTEM_AV_INFO
        case 35: return true; // SET_CONTROLLER_INFO
        case 37: return true; // SET_GEOMETRY
        case 38: *(const char**)data="Frozi"; return true; // GET_USERNAME
        case 39: *(unsigned*)data=0; return true; // GET_LANGUAGE
        case 44: return true; // SET_SERIALIZATION_QUIRKS (do not touch data)
        case 52: *(unsigned*)data=0; return true; // GET_CORE_OPTIONS_VERSION -> v0/GET_VARIABLE
        case 53: case 54: case 55: return true; // SET_CORE_OPTIONS(_INTL/_DISPLAY): ignore, never write
        case 56: *(unsigned*)data=4; return true; // GET_PREFERRED_HW_RENDER: OPENGLES3
        case 60: { struct { const char*msg; unsigned duration; unsigned prio;
                unsigned level; unsigned target; unsigned type; int8_t progress; } *m=data;
            if(m && m->msg) flog("[core msg ext] %s",m->msg); return true; } // SET_MESSAGE_EXT
        case 61: *(unsigned*)data=1; return true; // GET_INPUT_MAX_USERS
        case 62: return true; // SET_AUDIO_BUFFER_STATUS_CALLBACK: ignore, never write
        case 63: return true; // SET_MINIMUM_AUDIO_LATENCY
        case 70: return true; // SET_VARIABLE (core writing an option)
        case 74: *(bool*)data=true; return true; // GET_JIT_CAPABLE
        case 0x10000|36: return false; // SET_MEMORY_MAPS: not implemented
        case 0x10000|40: return false; // GET_CURRENT_SOFTWARE_FRAMEBUFFER
        case 0x10000|42: return true; // SET_SUPPORT_ACHIEVEMENTS
        case 0x10000|44: return true; // SET_HW_SHARED_CONTEXT
        case 0x10000|47: *(int*)data=audio_enabled?(1|2):(1|8); flog("GET_AUDIO_VIDEO_ENABLE audio=%d",audio_enabled); return true; // video | (audio or HARD_DISABLE_AUDIO)
        case 0x10000|49: *(bool*)data=false; return true; // GET_FASTFORWARDING
        case 0x10000|50: *(float*)data=60.0f; return true; // GET_TARGET_REFRESH_RATE
        default: flog("env cmd %u unhandled -> false",cmd); return false;
    }
}
static void video_cb(const void*data,unsigned w,unsigned h,size_t pitch){
    if(frames_run<5||(w!=(unsigned)fb_w||h!=(unsigned)fb_h))
        flog("video_cb %ux%u pitch=%zu hw=%d fmt=%d",w,h,pitch,data==(const void*)-1,pixel_format);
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
JNIEXPORT void JNICALL Java_de_frozican_n64tas_NativeLocal_nativeLog(JNIEnv*env,jobject thiz,jstring msg){
    const char*m=(*env)->GetStringUTFChars(env,msg,NULL);
    if(m){ flog("[app] %s",m); (*env)->ReleaseStringUTFChars(env,msg,m); }
}
JNIEXPORT void JNICALL Java_de_frozican_n64tas_NativeLocal_installLog(JNIEnv*env,jobject thiz,jstring dir){
    const char*dp=(*env)->GetStringUTFChars(env,dir,NULL);
    strncpy(sysdir,dp,sizeof sysdir-1); sysdir[sizeof sysdir-1]=0;
    snprintf(savedir,sizeof savedir,"%s/save",sysdir);
    mkdir(sysdir,0777); mkdir(savedir,0777);
    log_open(); // signal handler installed here, at CoreService start,
                // long before any core dlopen
    write_step("installLog done (handler armed)");
    (*env)->ReleaseStringUTFChars(env,dir,dp);
}
JNIEXPORT jstring JNICALL Java_de_frozican_n64tas_NativeLocal_lastError(JNIEnv*env,jobject thiz){
    return (*env)->NewStringUTF(env,last_error);
}
JNIEXPORT jboolean JNICALL Java_de_frozican_n64tas_NativeLocal_init(JNIEnv*env,jobject thiz,jstring corePath,jstring romPath,jstring dir,jboolean software){
    const char*cp=(*env)->GetStringUTFChars(env,corePath,NULL);
    const char*rp=(*env)->GetStringUTFChars(env,romPath,NULL);
    const char*dp=(*env)->GetStringUTFChars(env,dir,NULL);
    strncpy(sysdir,dp,sizeof sysdir-1); sysdir[sizeof sysdir-1]=0;
    snprintf(savedir,sizeof savedir,"%s/save",sysdir);
    mkdir(sysdir,0777); mkdir(savedir,0777);
    software_mode=(software==JNI_TRUE);
    audio_enabled=true;
    last_error[0]=0;
    log_open();
    core_is_parallel = strstr(cp,"parallel")!=NULL;
    flog("init core=%s rom=%s dir=%s software=%d parallel=%d",cp,rp,dp,(int)software_mode,(int)core_is_parallel);
    write_step("init enter");
    // v0.6: EGL is created ONLY if the core requests HW rendering
    // (SET_HW_RENDER). Safe/software mode must work even if EGL pbuffer
    // creation fails on this device -- v0.5 required EGL in both modes.
    hw_active=false;
    // Clean unload/reinit so loading a second ROM cannot crash on stale state.
    if(game_loaded && p_unload){ flog("unload previous game"); p_unload(); game_loaded=false; }
    if(core_initialized && p_deinit){
        if(hw_active && hw_context_destroy && egl_make_current()) hw_context_destroy();
        flog("deinit previous core"); p_deinit(); core_initialized=false; }
    free(rom_buf); rom_buf=NULL;
    static char loaded_core_path[512]="";
    if(core && strcmp(loaded_core_path,cp)){
        // Switching core (mupen -> parallel fallback): a fresh :core
        // process normally handles this, but never reuse wrong symbols.
        flog("core switch %s -> %s: dlclose old",loaded_core_path,cp);
        write_step("dlclose old core");
        dlclose(core); core=NULL;
    }
    if(!core){
        write_step("dlopen core start");
        flog("dlopen %s RTLD_NOW...",cp);
        core=dlopen(cp,RTLD_NOW|RTLD_LOCAL);
        if(!core){ flog("dlopen RTLD_NOW failed: %s (retry LAZY)",dlerror());
            core=dlopen(cp,RTLD_LAZY|RTLD_LOCAL); }
        if(!core){ snprintf(last_error,sizeof last_error,"dlopen: %s",dlerror()); flog("%s",last_error); write_step("dlopen FAILED"); goto fail; }
        strncpy(loaded_core_path,cp,sizeof loaded_core_path-1);
        flog("core dlopen ok handle=%p",core);
        write_step("dlopen core done");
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
        flog("symbols env=%p video=%p audio=%p batch=%p poll=%p state=%p init=%p deinit=%p load=%p unload=%p run=%p reset=%p sersize=%p ser=%p unser=%p mem=%p port=%p av=%p",
            (void*)p_set_env,(void*)p_set_video,(void*)p_set_audio,(void*)p_set_audio_batch,
            (void*)p_set_poll,(void*)p_set_state,(void*)p_init,(void*)p_deinit,(void*)p_load,
            (void*)p_unload,(void*)p_run,(void*)p_reset,(void*)p_ser_size,(void*)p_serialize,
            (void*)p_unserialize,(void*)p_mem_data,(void*)p_set_port,(void*)p_av_info);
        write_step("dlsym done");
        if(!p_set_env||!p_set_video||!p_init||!p_load||!p_run){
            snprintf(last_error,sizeof last_error,"core symbols missing"); goto fail; }
    }
    write_step("retro_set_environment");
    p_set_env(env_cb);
    write_step("retro_set_video_refresh"); p_set_video(video_cb);
    write_step("retro_set_audio_sample"); if(p_set_audio)p_set_audio(audio_cb);
    write_step("retro_set_audio_sample_batch"); if(p_set_audio_batch)p_set_audio_batch(audio_batch_cb);
    write_step("retro_set_input_poll"); if(p_set_poll)p_set_poll(poll_cb);
    write_step("retro_set_input_state"); if(p_set_state)p_set_state(state_cb);
    write_step("retro_init start");
    flog("retro_init..."); p_init(); core_initialized=true; flog("retro_init done");
    write_step("retro_init done");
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
    flog("ROM read ok size=%ld title=%.20s",sz,(char*)rom_buf+32);
    write_step("rom read done");
    struct game_info gi={rp,rom_buf,(size_t)sz,NULL};
    audio_head=0; audio_len=0; frames_run=0;
    flog("retro_load_game size=%ld hw_active=%d...",sz,(int)hw_active);
    write_step("retro_load_game start");
    bool ok=p_load(&gi);
    flog("retro_load_game -> %d hw_active=%d",ok,(int)hw_active);
    write_step(ok?"retro_load_game ok":"retro_load_game returned false");
    if(!ok){ snprintf(last_error,sizeof last_error,
        "retro_load_game failed (try Safe/Software mode in the menu)"); goto fail; }
    game_loaded=true;
    write_step("retro_set_controller_port_device");
    if(p_set_port) p_set_port(0,1); // RETRO_DEVICE_JOYPAD
    write_step("init done");
    (*env)->ReleaseStringUTFChars(env,corePath,cp);
    (*env)->ReleaseStringUTFChars(env,romPath,rp);
    (*env)->ReleaseStringUTFChars(env,dir,dp);
    flog("loaded %s (software=%d hw=%d)",rp,(int)software_mode,(int)hw_active);
    return JNI_TRUE;
fail:
    if(game_loaded && p_unload){ p_unload(); game_loaded=false; }
    (*env)->ReleaseStringUTFChars(env,corePath,cp);
    (*env)->ReleaseStringUTFChars(env,romPath,rp);
    (*env)->ReleaseStringUTFChars(env,dir,dp);
    return JNI_FALSE;
}
JNIEXPORT void JNICALL Java_de_frozican_n64tas_NativeLocal_runFrame(JNIEnv*env,jobject thiz,jint btn,jint sx,jint sy){
    buttons=btn; stick_x=sx; stick_y=sy;
    if(!game_loaded) return;
    if(hw_active && !egl_make_current()) return;
    if(frames_run<10) flog("retro_run frame %ld...",frames_run);
    if(p_run){ p_run(); frames_run++; }
    if(frames_run<=10) flog("retro_run done, fb %dx%d",fb_w,fb_h);
}
JNIEXPORT void JNICALL Java_de_frozican_n64tas_NativeLocal_reset(JNIEnv*env,jobject thiz){
    if(game_loaded && p_reset && (!hw_active || egl_make_current())){
        flog("retro_reset"); p_reset(); frames_run++; }
}
JNIEXPORT jint JNICALL Java_de_frozican_n64tas_NativeLocal_audioRate(JNIEnv*env,jobject thiz){
    if(!p_av_info) return 44100;
    struct av_info av; memset(&av,0,sizeof av); p_av_info(&av);
    int r=(int)(av.timing.sample_rate+0.5);
    return r>0?r:44100;
}
JNIEXPORT jshortArray JNICALL Java_de_frozican_n64tas_NativeLocal_getAudio(JNIEnv*env,jobject thiz){
    jshortArray a=(*env)->NewShortArray(env,audio_len);
    if(audio_len>0){
        int first=AUDIO_CAP-audio_head; if(first>audio_len)first=audio_len;
        (*env)->SetShortArrayRegion(env,a,0,first,(jshort*)(audio_buf+audio_head));
        if(audio_len>first) (*env)->SetShortArrayRegion(env,a,first,audio_len-first,(jshort*)audio_buf);
    }
    audio_head=0; audio_len=0;
    return a;
}
JNIEXPORT jintArray JNICALL Java_de_frozican_n64tas_NativeLocal_frameInfo(JNIEnv*env,jobject thiz){
    jintArray a=(*env)->NewIntArray(env,2); jint v[2]={fb_w,fb_h};
    (*env)->SetIntArrayRegion(env,a,0,2,v); return a;
}
JNIEXPORT jintArray JNICALL Java_de_frozican_n64tas_NativeLocal_getFrame(JNIEnv*env,jobject thiz){
    if(!fb) return (*env)->NewIntArray(env,0);
    jintArray a=(*env)->NewIntArray(env,fb_w*fb_h);
    (*env)->SetIntArrayRegion(env,a,0,fb_w*fb_h,(jint*)fb); return a;
}
// Scaled frame in one JNI copy: [w,h,pixels...], <=320x240. Avoids copying
// a full 640x480 IntArray through JNI+Binder then downscaling in Kotlin.
JNIEXPORT jintArray JNICALL Java_de_frozican_n64tas_NativeLocal_getFrameScaled(JNIEnv*env,jobject thiz){
    if(!fb||fb_w<=0||fb_h<=0) return (*env)->NewIntArray(env,2);
    int stepx=fb_w>320?2:1, stepy=fb_h>240?2:1;
    int ow=(fb_w+stepx-1)/stepx, oh=(fb_h+stepy-1)/stepy;
    jintArray a=(*env)->NewIntArray(env,2+ow*oh);
    jint hdr[2]={ow,oh}; (*env)->SetIntArrayRegion(env,a,0,2,hdr);
    if(stepx==1&&stepy==1){ (*env)->SetIntArrayRegion(env,a,2,ow*oh,(jint*)fb); return a; }
    jint*out=malloc((size_t)ow*oh*4); int i=0;
    for(int y=0;y<oh;y++) for(int x=0;x<ow;x++) out[i++]=(jint)fb[(y*stepy)*fb_w+x*stepx];
    (*env)->SetIntArrayRegion(env,a,2,ow*oh,out); free(out); return a;
}
JNIEXPORT jbyteArray JNICALL Java_de_frozican_n64tas_NativeLocal_serialize(JNIEnv*env,jobject thiz){
    // Never serialize before the first frame ran: Mupen64Plus-Next can
    // crash serialising a freshly loaded, never-run game (v0.3 bug).
    if(!game_loaded||frames_run<1){ snprintf(last_error,sizeof last_error,"serialize before first frame"); return NULL; }
    if(!p_ser_size||(hw_active&&!egl_make_current())) return NULL;
    size_t sz=p_ser_size(); flog("serialize size=%zu",sz); if(!sz) return NULL;
    void*buf=malloc(sz); if(!p_serialize(buf,sz)){free(buf);
        snprintf(last_error,sizeof last_error,"retro_serialize failed"); return NULL;}
    jbyteArray a=(*env)->NewByteArray(env,sz);
    (*env)->SetByteArrayRegion(env,a,0,sz,buf); free(buf); return a;
}
JNIEXPORT jboolean JNICALL Java_de_frozican_n64tas_NativeLocal_unserialize(JNIEnv*env,jobject thiz,jbyteArray data){
    if(!game_loaded||!p_unserialize||!data||(hw_active&&!egl_make_current())) return JNI_FALSE;
    jsize sz=(*env)->GetArrayLength(env,data);
    if(p_ser_size && (size_t)sz!=p_ser_size()){
        snprintf(last_error,sizeof last_error,"savestate size %d != core size %zu",sz,p_ser_size());
        return JNI_FALSE; }
    void*buf=malloc(sz); (*env)->GetByteArrayRegion(env,data,0,sz,buf);
    bool ok=p_unserialize(buf,sz); free(buf); return ok?JNI_TRUE:JNI_FALSE;
}
JNIEXPORT jbyteArray JNICALL Java_de_frozican_n64tas_NativeLocal_readRam(JNIEnv*env,jobject thiz,jint addr,jint len){
    if(!p_mem_data) return NULL;
    uint8_t*mem=p_mem_data(2); size_t msz=p_mem_size?p_mem_size(2):0;
    if(!mem||addr<0||(size_t)(addr+len)>msz) return NULL;
    jbyteArray a=(*env)->NewByteArray(env,len);
    (*env)->SetByteArrayRegion(env,a,0,len,(jbyte*)(mem+addr)); return a;
}
JNIEXPORT jint JNICALL Java_de_frozican_n64tas_NativeLocal_ramSize(JNIEnv*env,jobject thiz){
    return p_mem_size?(jint)p_mem_size(2):0;
}
