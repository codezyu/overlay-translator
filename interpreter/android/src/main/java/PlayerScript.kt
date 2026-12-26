package app.interpreter.bili

// Player DOM access stays on the allowlisted Bilibili page.
object PlayerScript {
    // The native player already advanced the narration clock. Synchronizing the
    // WebView to that same position is not a user seek. Commit the counter only
    // once the WebView has landed, after its asynchronous seeked event.
    fun returnFromAudio(position: Long, jumps: Int, rate: Double) = """
        if(!v.paused)v.pause();
        delete v.dataset.hold;delete v.dataset.scriptHold;
        delete v.dataset.manualSeek;delete v.dataset.playError;
        delete v.dataset.restoreAttempts;delete v.dataset.restoreAt;
        if(v.readyState<1 || v.seeking) return JSON.stringify({returning:true});
        const at=Math.min(${position/1000.0},Number.isFinite(v.duration)?v.duration:Infinity);
        if(Math.abs(v.currentTime-at)>0.25){
            try{v.currentTime=at}catch(e){}
            return JSON.stringify({returning:true});
        }
        if(v.playbackRate!==$rate)try{v.playbackRate=$rate}catch(e){}
        v.dataset.jumps=String($jumps);
        v.__interpClock={time:v.currentTime,at:now,rate:v.playbackRate,jumps:v.dataset.jumps};
        delete v.dataset.finished;
    """.trimIndent()

    const val rewind = """
        if(!manual && !window.__interpGesture){
            if(v.readyState<1 || v.seeking)return JSON.stringify({rewinding:true});
            if(v.currentTime>0.1 || v.ended){
                v.pause();
                try{v.currentTime=0}catch(e){}
                return JSON.stringify({rewinding:true});
            }
        }
    """

    // Preserve the video's actual state, including a temporary wait for
    // narration. A user pause must survive an explicit seek.
    fun seek(ms: Long, canResume: Boolean): String {
        require(ms >= 0)
        return """
            const wasHeld=!!(v.dataset.scriptHold||v.dataset.hold);
            const resume=$canResume && (!v.paused || wasHeld) && !v.ended;
            delete v.dataset.scriptHold;delete v.dataset.hold;delete v.dataset.playError;
            v.dataset.manualSeek='1';
            if(!resume)v.pause();
            v.currentTime=${ms/1000.0};
            if(resume && v.paused)v.play().catch(e=>v.dataset.playError=e.name)
        """.trimIndent()
    }

    fun build(cmd:String,targetVolume:Double,resumeSeconds:Double):String = """(()=>{
            if(!window.__interpVisible){window.__interpVisible=1;
                for(const event of ['pointerdown','keydown']) document.addEventListener(event,e=>{
                    if(e.isTrusted)window.__interpGesture=performance.now()
                },true);
                try{Object.defineProperty(document,'hidden',{configurable:true,get:()=>false})}catch(e){}
                try{Object.defineProperty(document,'visibilityState',{configurable:true,get:()=>'visible'})}catch(e){}
                try{Object.defineProperty(document,'webkitHidden',{configurable:true,get:()=>false});
                    Object.defineProperty(document,'webkitVisibilityState',{configurable:true,get:()=>'visible'})}catch(e){}
                try{const stop=e=>e.stopImmediatePropagation();
                    document.addEventListener('visibilitychange',stop,true);
                    document.addEventListener('webkitvisibilitychange',stop,true)}catch(e){}
            }
            const v=document.querySelector('video');if(!v)return JSON.stringify({missing:true});
            v.dataset.targetVolume=String($targetVolume);
            if(Math.abs(v.volume-$targetVolume)>0.001||v.muted!==($targetVolume<=0)){v.volume=$targetVolume;v.muted=($targetVolume<=0)}
            if(!v.dataset.timeline){v.dataset.timeline='1';v.dataset.jumps='0';
            const syncVol=()=>{const t=+v.dataset.targetVolume;
                if(!isNaN(t)&&(Math.abs(v.volume-t)>0.001||v.muted!==(t<=0))){v.volume=t;v.muted=(t<=0)}};
            v.addEventListener('play',()=>{delete v.dataset.scriptHold;delete v.dataset.hold;delete v.dataset.playError;syncVol()});
            v.addEventListener('volumechange',syncVol);
            v.addEventListener('ended',()=>{v.dataset.finished='1'});
            for(const event of ['play','seeking'])v.addEventListener(event,()=>{delete v.dataset.finished});
            for(const event of ['seeking','ended'])v.addEventListener(event,()=>{delete v.dataset.scriptHold;delete v.dataset.hold});
            v.addEventListener('seeked',()=>{
                v.dataset.jumps=String(+v.dataset.jumps+1);
                if(performance.now() - window.__interpGesture < 2500)v.dataset.manualSeek='1';
                syncVol()
            })}
            const target=$resumeSeconds;
            const invalid=target>0&&Number.isFinite(v.duration)&&v.duration>0&&target>=v.duration;
            const manual=!!v.dataset.manualSeek;
            const now=performance.now();
            // A restored media position can change before our seeked listener runs.
            // Count clock discontinuities too, but never infer a jump from a slow poll.
            if(!v.seeking && v.readyState>=1 && !v.ended){
                const last=v.__interpClock;
                if(last && last.jumps===v.dataset.jumps){
                    const delta=v.currentTime-last.time;
                    const elapsed=(now-last.at)/1000;
                    const limit=elapsed*Math.max(last.rate,v.playbackRate)+1.5;
                    if(delta < -0.5 || delta > limit)
                        v.dataset.jumps=String(+v.dataset.jumps+1);
                }
                v.__interpClock={time:v.currentTime,at:now,rate:v.playbackRate,jumps:v.dataset.jumps};
            }
            const attempts=+(v.dataset.restoreAttempts||0);
            const retryDue=!attempts || now-(+v.dataset.restoreAt)>1000;
            if(target>0&&!manual&&!invalid&&!v.ended&&v.readyState>=1&&!v.seeking&&
                    v.currentTime+0.1<target&&attempts<3&&retryDue){
                v.dataset.restoreAttempts=String(attempts+1);
                v.dataset.restoreAt=String(now);
                try{v.currentTime=target}catch(e){}
            }
            $cmd;
            let mediaCid=0;
            const stream=(v.currentSrc||'').split('?')[0].match(/\/upgcxcode\/\d+\/\d+\/(\d+)\/\1-/);
            if(stream) mediaCid=Number(stream[1]);
            if(!mediaCid)try{mediaCid=Number(window.player?.getVideoInfo?.()?.cid)||0}catch(e){}
            if(!mediaCid)try{mediaCid=Number(new URL(location.href).searchParams.get('cid'))||0}catch(e){}
            if(v.readyState<1 || v.seeking) mediaCid=0;
            return JSON.stringify({mediaCid,manualSeek:manual,invalidResume:invalid,seekBusy:v.seeking||v.readyState<1,restoreFailed:attempts>=3&&retryDue,dropped:v.getVideoPlaybackQuality?.().droppedVideoFrames||0,buffering:!v.paused&&!v.seeking&&v.readyState<3,t:v.currentTime,scriptHold:!!v.dataset.scriptHold&&v.paused,held:!!v.dataset.hold&&v.paused,ended:v.ended||(v.paused&&!!v.dataset.finished),paused:v.paused,error:v.paused?v.dataset.playError:'',p:v.paused||v.ended||v.seeking||v.readyState<3,r:v.playbackRate,n:+v.dataset.jumps,a:v.muted?0:v.volume,d:Number.isFinite(v.duration)?v.duration:0})
        })()"""
}
