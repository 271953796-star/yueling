package home.moonbell;

// 16 kHz mono, 320 samples/frame. Levels are relative dBFS, not calibrated dB SPL.
final class Detector {
    static final int FRAME=320;
    int frame, run, quiet, bursts, first, strong, zero;
    int lastSoft=-1000,lastStrong=-1000;
    double floor=-65, level=-100;
    boolean active;
    void clearRun(){
        run=quiet=bursts=strong=zero=0;
        active=false;
    }
    // 0 normal, 1 short, 2 sustained/repeated, 3 loud, -1 digital silence
    int feed(short[] s,int sensitivity){
        long energy=0; int cross=0;
        for(int i=0;i<FRAME;i++){
            int x=s[i];energy+=(long)x*x;
            if(i>0 && (s[i-1]<0)!=(x<0))cross++;
        }
        frame++;
        level=10*Math.log10((energy+1.0)/(FRAME*1073741824.0));
        zero=energy==0?zero+1:0;
        if(zero>=150)return -1;
        if(frame<=100){
            double db=Math.max(-82,Math.min(-35,level));
            floor=frame==1?db:.94*floor+.06*db;
            return 0;
        }
        double threshold=Math.max(-69, floor+12-3*sensitivity);
        boolean loud=level>Math.max(-22,floor+22-2*sensitivity);
        boolean up=level>threshold && (cross>=2 && cross<165 || level>threshold+5);
        if(!active && !up)floor+=Math.max(-.19,Math.min(.12,(Math.max(-82,Math.min(-32,level))-floor)*.02));
        strong=loud?strong+1:0;
        if(up){quiet=0;run++;}
        else if(++quiet>=10){run=0;active=false;}
        else if(!active)run=Math.max(0,run-1);
        if(frame-first>350){bursts=0;}
        boolean edge=run>=6 && !active;
        if(edge){active=true; if(bursts==0)first=frame; bursts++;}
        if(strong>=4 && frame-lastStrong>=180){
            lastStrong=lastSoft=frame;bursts=0;return 3;
        }
        if((bursts>=2||run>=60) && frame-lastStrong>=180){
            lastStrong=lastSoft=frame;bursts=0;return 2;
        }
        if(edge && frame-lastSoft>=45){lastSoft=frame;return 1;}
        return 0;
    }
}
