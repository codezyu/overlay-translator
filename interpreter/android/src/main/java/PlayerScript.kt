package app.interpreter.bili

// Player DOM access stays on the allowlisted Bilibili page.
object PlayerScript {
    fun build(cmd:String,targetVolume:Double,resumeSeconds:Double):String = """(()=>{
            if(!window.__interpVisible){window.__interpVisible=1;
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
            for(const event of ['seeking','ended'])v.addEventListener(event,()=>{delete v.dataset.scriptHold;delete v.dataset.hold});
            v.addEventListener('seeked',()=>{v.dataset.jumps=String(+v.dataset.jumps+1);syncVol()})}
            if ($resumeSeconds > 0 && !v.dataset.resumeBound) {
                v.dataset.resumeBound='1';
                const restore=()=>{
                    if(v.readyState<1)return;
                    v.removeEventListener('loadedmetadata',restore);
                    if(Number.isFinite(v.duration) && v.duration>0 && $resumeSeconds>=v.duration){
                        v.dataset.jumps=String(+v.dataset.jumps+1);
                        return;
                    }
                    if(v.currentTime<0.5)
                        v.currentTime=$resumeSeconds;
                };
                if(v.readyState>=1)restore();else v.addEventListener('loadedmetadata',restore);
            }
            $cmd;
            return JSON.stringify({dropped:v.getVideoPlaybackQuality?.().droppedVideoFrames||0,buffering:!v.paused&&!v.seeking&&v.readyState<3,t:v.currentTime,scriptHold:!!v.dataset.scriptHold&&v.paused,held:!!v.dataset.hold&&v.paused,ended:v.ended,paused:v.paused,error:v.paused?v.dataset.playError:'',p:v.paused||v.ended||v.seeking||v.readyState<3,r:v.playbackRate,n:+v.dataset.jumps,a:v.muted?0:v.volume,d:Number.isFinite(v.duration)?v.duration:0})
        })()"""
}
