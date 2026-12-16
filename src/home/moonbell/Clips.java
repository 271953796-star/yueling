package home.moonbell;

import java.util.*;

// Bounded memory only. A recording cannot be started by a network request.
final class Clips {
    static final int PRE=32000, TOTAL=96000, TTL=120000;
    private final short[] ring=new short[PRE];
    private int cursor, filled;
    private boolean enabled;
    private final ArrayDeque<Segment> parts=new ArrayDeque<>();
    private static final class Segment{
        long id,at; int n;
        final short[] pcm=new short[TOTAL];
        void wipe(){Arrays.fill(pcm,(short)0);}
    }
    synchronized boolean enabled(){return enabled;}
    synchronized void set(boolean flag){
        enabled=flag;
        Arrays.fill(ring,(short)0);cursor=filled=0;
        for(Segment p:parts)p.wipe();
        parts.clear();
    }
    synchronized void prune(long now){
        while(!parts.isEmpty() && now-parts.getFirst().at>=TTL)parts.removeFirst().wipe();
    }
    synchronized void feed(short[] frame,long now){
        if(!enabled)return;
        prune(now);
        for(Segment p:parts){
            if(p.n<TOTAL){
                int n=Math.min(frame.length,TOTAL-p.n);
                System.arraycopy(frame,0,p.pcm,p.n,n);p.n+=n;
            }
        }
        for(short s:frame){ring[cursor]=s;cursor=(cursor+1)%PRE;}
        filled=Math.min(PRE,filled+frame.length);
    }
    synchronized void trigger(long id,long now){
        if(!enabled)return;
        prune(now);
        while(parts.size()>=16)parts.removeFirst().wipe();
        Segment p=new Segment();p.id=id;p.at=now;p.n=PRE;
        int start=(cursor+PRE-filled)%PRE;
        for(int i=0;i<filled;i++)p.pcm[PRE-filled+i]=ring[(start+i)%PRE];
        parts.addLast(p);
    }
    synchronized byte[] get(long id,long now){
        prune(now);
        if(!enabled||id<=0)return null;
        for(Segment p:parts){
            if(p.id==id && p.n==TOTAL){
                byte[] out=new byte[TOTAL*2];
                for(int i=0;i<TOTAL;i++){
                    out[2*i]=(byte)p.pcm[i];out[2*i+1]=(byte)(p.pcm[i]>>8);
                }
                return out;
            }
        }
        return null;
    }
}
