package home.moonbell;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.AEADBadTagException;
public class Check {
    static int count;
    static void ok(boolean condition,String label){
        if(!condition)throw new AssertionError(label);
        System.out.println("PASS "+(++count)+"  "+label);
    }
    static void speechCodec(){
        short[] samples = {0,0,1000,1000,-1000,-1000,32767,32767,-32768,-32768};
        byte[] audio=SpeechCodec.encode(samples);
        ok(Arrays.equals(audio,new byte[]{(byte)0xff,(byte)0xce,0x4e,(byte)0x80,0}),
            "live audio matches G.711 mu-law sample vectors");
        short[] reconstructed=new short[audio.length];
        SpeechCodec.decode(audio,reconstructed);
        ok(Arrays.equals(reconstructed,new short[]{0,988,-988,32124,-32124}),
            "live audio decodes mono samples at half the input sample count");
    }
    static short[] tone(int amp){
        short[] a=new short[320];
        for(int i=0;i<320;i++)a[i]=(short)(amp*Math.sin(i*Math.PI/25));
        return a;
    }
    static int run(Detector d,int amp,int n){
        int max=0;short[] s=tone(amp);
        for(int i=0;i<n;i++){int r=d.feed(s,0);if(r<0)return r;max=Math.max(max,r);}
        return max;
    }
    static void wire(boolean wrong)throws Exception{
        String pin=Wire.code();
        try(ServerSocket srv=new ServerSocket(0,2,InetAddress.getLoopbackAddress())){
            FutureTask<Boolean> t=new FutureTask<>(()->{
                try(Socket s=srv.accept()){
                    Wire a=new Wire(s,pin,true);
                    long[] fields=a.receive();
                    if(fields[3]!=37||wrong)return false;
                    a.send(1,2,3,4,5,6);
                    byte[] dat=new byte[Clips.TOTAL*2];dat[10]=72;dat[dat.length-1]=60;a.sendClip(dat);
                    a.send(7,8,9,0,1,2);
                    return dat[10]==0;
                }catch(AEADBadTagException ex){return wrong;}
            });
            Thread thread=new Thread(t);thread.setDaemon(true);thread.start();
            try(Socket s=new Socket(srv.getInetAddress(),srv.getLocalPort())){
                Wire b=new Wire(s,wrong?Wire.code():pin,false);
                b.send(1,0,0,37,0,0);
                if(!wrong){
                    ok(b.receive()[4]==5,"event message");
                    byte[] z=b.readClip();
                    ok(z[10]==72&&z[z.length-1]==60&&z.length==192000,"encrypted 6 s clip");
                    ok(b.receive()[0]==7,"next status after playback");
                }
                ok(t.get(6,TimeUnit.SECONDS),wrong?"reject wrong code":"clear sent buffer");
            }
        }
    }
    static void mediaWire()throws Exception{
        String pin=Wire.code();
        try(ServerSocket listener=new ServerSocket(0,2,InetAddress.getLoopbackAddress())){
            FutureTask<Boolean> room=new FutureTask<>(()->{
                try(Socket socket=listener.accept()){
                    Wire connection=new Wire(socket,pin,true,"moonbell:media:1");
                    long[] header=connection.receive();
                    byte[] speech=connection.readPayload((int)header[1],192000);
                    connection.send(1,4,0,0,0,0);
                    connection.sendPayload(new byte[]{3,5,7,9},262144);
                    connection.send(1,0,0,0,0,0);
                    connection.send(1,3,0,0,0,0);
                    connection.sendPayload(new byte[]{12,34,56},262144);
                    return header[0]==1 && Arrays.equals(speech,new byte[]{2,4,6,8});
                }
            });
            Thread serving=new Thread(room);serving.setDaemon(true);serving.start();
            try(Socket socket=new Socket(listener.getInetAddress(),listener.getLocalPort())){
                Wire remote=new Wire(socket,pin,false,"moonbell:media:1");
                remote.send(1,4,0,0,0,0);
                remote.sendPayload(new byte[]{2,4,6,8},192000);
                long[] frame=remote.receive();
                ok(room.get(6,TimeUnit.SECONDS),"media channel delivers encrypted talk audio to room");
                ok(frame[0]==1 && Arrays.equals(new byte[]{3,5,7,9},
                    remote.readPayload((int)frame[1],262144)),"media channel delivers encrypted video bytes to receiver");
                long[] heartbeat=remote.receive();
                long[] nextFrame=remote.receive();
                ok(heartbeat[0]==1 && heartbeat[1]==0 && nextFrame[0]==1 && nextFrame[1]==3
                    && Arrays.equals(new byte[]{12,34,56},remote.readPayload((int)nextFrame[1],262144)),
                    "video transport receives a second frame after a heartbeat without another request");
                try { remote.readPayload(262145,262144); throw new AssertionError(); }
                catch(java.io.IOException expected){ok(true,"oversize media rejected before reading");}
            }
            FutureTask<Boolean> isolated=new FutureTask<>(()->{
                try(Socket socket=listener.accept()){
                    Wire connection=new Wire(socket,pin,true,"moonbell:media:1");
                    connection.receive();
                    return false;
                }catch(AEADBadTagException expected){return true;}
            });
            Thread rejecting=new Thread(isolated);rejecting.setDaemon(true);rejecting.start();
            try(Socket socket=new Socket(listener.getInetAddress(),listener.getLocalPort())){
                Wire alertSession=new Wire(socket,pin,false);
                alertSession.send(1,4,0,0,0,0);
                ok(isolated.get(6,TimeUnit.SECONDS),"alert protocol cannot authenticate on media socket");
            }
        }
    }
    static void privateWire(boolean wrongKey)throws Exception{
        final String key=String.join("",Collections.nCopies(64,"3"));
        final String scope="moonbell:private:1:alert";
        try(ServerSocket listener=new ServerSocket(0,2,InetAddress.getLoopbackAddress())){
            FutureTask<Boolean> room=new FutureTask<>(()->{
                try(Socket socket=listener.accept()){
                    Wire wire=new Wire(socket,key,true,scope);
                    long[] packet=wire.receive();
                    if(packet[0]!=17)return false;
                    wire.send(1,0,0,0,0,0);
                    return !wrongKey;
                }catch(AEADBadTagException bad){return wrongKey;}
            });
            Thread thread=new Thread(room);thread.setDaemon(true);thread.start();
            try(Socket socket=new Socket(listener.getInetAddress(),listener.getLocalPort())){
                Wire wire=new Wire(socket,wrongKey?key.replace('3','4'):key,false,scope);
                wire.send(17,13,1,2,3,0);
                if(!wrongKey)ok(wire.receive()[0]==1,"private session exchanges authenticated packets after ephemeral ECDH");
                if(wrongKey)ok(room.get(6,TimeUnit.SECONDS),"wrong private pairing key rejected");
                else room.get(6,TimeUnit.SECONDS);
            }
        }
    }
    public static void main(String[] a)throws Exception{
        ok(Wire.parse("192.168.1.2")!=null && Wire.parse("100.64.0.1")!=null && Wire.parse("100.127.200.4")!=null,"local and tailnet");
        ok(Wire.parse("8.8.8.8")==null && Wire.parse("100.128.0.1")==null && Wire.parse("127.0.0.1")==null && Wire.parse("10.1.1.256")==null,"reject public or malformed IP");
        Detector d=new Detector();
        ok(run(d,60,200)==0,"calibration and steady background");
        ok(run(d,1000,8)==1,"single short sound");
        run(d,60,19);ok(run(d,1000,8)==2,"repeated sound");
        run(d,60,250);ok(run(d,1000,65)==2,"sustained sound");
        run(d,60,250);ok(run(d,10000,5)==3,"loud sound");
        ok(run(d,0,160)==-1,"digital silence fault");
        Clips c=new Clips();
        short[] f=new short[320];
        c.trigger(1,100);ok(c.get(1,6000)==null,"recording off by default");
        c.set(true);
        for(int i=0;i<115;i++){Arrays.fill(f,(short)i);c.feed(f,i*20);}
        c.trigger(2,2300);
        for(int i=0;i<199;i++){Arrays.fill(f,(short)90);c.feed(f,2300+i*20);}
        ok(c.get(2,6280)==null,"reject partial clip");
        c.feed(f,6300);byte[] z=c.get(2,6301);
        ok(z[0]==15&&z[63998]==114&&z[64000]==90&&z[191998]==90,"2 s pre-trigger ring and 4 s tail");
        ok(c.get(2,122299)!=null&&c.get(2,122300)==null,"expire after 120 s");
        c.trigger(3,130000);for(int i=0;i<200;i++)c.feed(f,130000+i*20);
        c.set(false);c.set(true);ok(c.get(3,135000)==null,"purge on disable");
        wire(false);wire(true);
        mediaWire();
        privateWire(false);
        privateWire(true);
        speechCodec();
        System.out.println("ALL PASSED "+count);
    }
}
