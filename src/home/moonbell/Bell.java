package home.moonbell;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.net.wifi.WifiManager;
import android.os.*;
import java.net.*;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class Bell extends Service {
    static final int OFF=0, WARM=1, ON=2, BAD=3;
    static final String[] MIC={"麦克风关闭 · 仅测试","正在校准 · 请安静 2 秒","声音检测中","采音中断 · 请在卧室端检查"};
    static final String[] LABEL={"","短时声音","持续或重复声音","较强声音","主动呼叫","测试提醒","连接中断","采音中断","卧室端已关闭检测"};
    static final String[] SENSE={"低","标准","高"};
    static final String ACTION="home.moonbell.";
    static volatile Bell live;
    static volatile String problem="";
    final Handler main=new Handler(Looper.getMainLooper());
    final MediaLink media=new MediaLink(this);
    volatile PrivateLink privateLink;
    final Set<Socket> sockets=Collections.synchronizedSet(new HashSet<>());
    final ExecutorService pool=Executors.newFixedThreadPool(6);
    final AtomicInteger clients=new AtomicInteger();
    final ArrayDeque<Event> events=new ArrayDeque<>();
    final ArrayDeque<String> entries=new ArrayDeque<>();
    final long boot=Wire.rng.nextLong();
    private volatile long cursor;
    volatile boolean running, room, online;
    volatile int mic, sensitivity=1, db=-100, noise=-100;
    volatile long lastFrame, lastSeen, latest, delivered, checked, received, confirmed;
    volatile String pin, address, info="准备连接", lastAlert="", error="";
    volatile ServerSocket server;
    volatile int generation;
    private long epoch;
    private PowerManager.WakeLock power;
    private WifiManager.WifiLock wifi;
    private NotificationManager notices;
    private int mode=-1, repeats, pending;
    private long repeatAt, lastNotify;
    private volatile boolean wasUp;
    private PairMemory directPair;
    final Clips clips=new Clips();
    volatile long request;
    volatile boolean clipOn;
    final ArrayDeque<Review> reviews=new ArrayDeque<>();
    static class Review{
        long id,start; String label;
        Review(long id,int type,long age){this.id=id;start=now()-age;label=time()+"  "+LABEL[type];}
    }
    String playback="";
    AudioTrack player;
    void stopPlay(){
        request=0;
        if(player!=null){try{player.stop();}catch(Exception ignored){}player.release();player=null;}
        playback="";
    }
    void ask(long id){
        stopPlay();playback="正在接收加密片段…";request=id;
    }
    void play(long id,byte[] data){
        try{
            if(!running||id!=request||id==0)return;
            request=0;
            if(data==null){playback="片段未完成、已清除或已过期";return;}
            AudioTrack track=new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                  .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(16000)
                  .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(data.length).build();
            player=track;
            if(track.write(data,0,data.length)!=data.length)throw new IOException();
            track.play();playback="正在播放 · 6 秒";
            main.postDelayed(()->{if(player==track)stopPlay();},6300);
        }catch(Exception e){stopPlay();playback="播放失败，请检查音频输出";}
        finally{if(data!=null)Arrays.fill(data,(byte)0);}
    }
    static long now(){return SystemClock.elapsedRealtime();}
    static String time(){return new SimpleDateFormat("HH:mm:ss",Locale.US).format(new Date());}
    synchronized void log(String line){
        entries.addFirst(time()+"   "+line);
        while(entries.size()>8)entries.removeLast();
    }
    synchronized String history(){
        StringBuilder b=new StringBuilder();
        for(String s:entries){if(b.length()>0)b.append("\n");b.append(s);}
        return b.length()==0?"暂无事件":b.toString();
    }
    static final class Event{
        final long id, at;
        final int type;
        Event(long id,int type){this.id=id;this.type=type;at=now();}
    }
    synchronized void event(int type){
        if(!running||!room)return;
        Event e=new Event(latest+1,type);
        if(type>=1&&type<=3)clips.trigger(e.id,e.at);
        events.addLast(e); latest=e.id;
        while(events.size()>32)events.removeFirst();
        log("#"+e.id+"  "+LABEL[type]);
    }
    synchronized long[] state(long index,long ack,long seen){
        if(ack>delivered&&ack<=latest)delivered=ack;
        if(seen>checked&&seen<=delivered)checked=seen;
        long t=now();
        for(Event e:events){
            if(e.id>index && t-e.at<Clips.TTL)return new long[]{e.id,e.type,t-e.at,mic,boot,0};
        }
        return new long[]{latest,0,0,mic,boot,0};
    }
    void channels(){
        notices=getSystemService(NotificationManager.class);
        for(int j=0;j<3;j++){
            NotificationChannel c=new NotificationChannel("bell"+j,
                new String[]{"运行状态","轻提醒","呼叫、持续声音与故障"}[j],
                j==0?NotificationManager.IMPORTANCE_LOW:j==1?NotificationManager.IMPORTANCE_DEFAULT:NotificationManager.IMPORTANCE_HIGH);
            c.setSound(null,null);c.setShowBadge(j>0);
            if(j>0){c.enableVibration(true);c.setVibrationPattern(j==1?new long[]{0,180}:new long[]{0,420,230,460,230,540});}
            notices.createNotificationChannel(c);
        }
    }
    boolean noticeOk(){
        if(!notices.areNotificationsEnabled())return false;
        for(int i=1;i<3;i++){
            NotificationChannel c=notices.getNotificationChannel("bell"+i);
            if(c==null || !c.shouldVibrate() || c.getImportance()<NotificationManager.IMPORTANCE_DEFAULT)return false;
        }
        return true;
    }
    Notification note(int channel,String line){
        PendingIntent tap=PendingIntent.getActivity(this,0,new Intent(this,Home.class),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b=new Notification.Builder(this,"bell"+channel).setContentIntent(tap)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setSmallIcon(R.drawable.status)
            .setContentTitle(channel==0?(room?"月铃 · 卧室端":"月铃 · 接收端"):"月铃 · "+line)
            .setContentText(channel==0?line:"点开查看并确认").setOngoing(channel==0)
            .setOnlyAlertOnce(channel==0).setAutoCancel(channel!=0);
        if(channel==0)b.addAction(new Notification.Action.Builder((android.graphics.drawable.Icon)null,"停止",PendingIntent.getService(this,1,new Intent(this,Bell.class).setAction(ACTION+"stop"),PendingIntent.FLAG_IMMUTABLE)).build());
        if(channel==0&&room&&media.cameraUntil>now()){
            PendingIntent revoke=PendingIntent.getService(this,2,new Intent(this,Bell.class)
                .setAction(ACTION+"revokeVideo"),PendingIntent.FLAG_IMMUTABLE);
            b.addAction(new Notification.Action.Builder((android.graphics.drawable.Icon)null,"关闭视频",revoke).build());
        }
        return b.build();
    }
    void foreground(){
        String status=room?MIC[mic]:(online?"已连接 · "+MIC[mic]:"等待卧室端连接");
        if(room && media.cameraActive())status="摄像头使用中 · 正在远程查看";
        else if(room && media.cameraUntil>now())status+=" · 临时视频已允许";
        Notification n=note(0,status);
        if(Build.VERSION.SDK_INT>=29){
            int type=ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            if(room&&(mic==ON||mic==WARM)&&Build.VERSION.SDK_INT>=30)type|=ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            if(room&&media.cameraUntil>now()&&Build.VERSION.SDK_INT>=30)type|=ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
            startForeground(1,n,type);
        }else startForeground(1,n);
    }
    void alert(int type){
        if(!running||room)return;
        lastAlert=LABEL[type];log(lastAlert);
        if(type==1 && pending>0)return;
        int ch=type==1?1:2;
        notices.notify(ch+10,note(ch,LABEL[type]));
        lastNotify=now();
        if(type>=2 && type<=4 || type==6||type==7||type==8){
            pending=type;repeats=2;repeatAt=now()+12000;
        }
    }
    String waiting(){return pending==0?"":LABEL[pending]+" · 待确认";}
    void acknowledge(){
        confirmed=received;
        pending=0;repeats=0;
        notices.cancel(11);notices.cancel(12);
        log("已手动确认"+(confirmed>0?" · 截至 #"+confirmed:""));
    }
    final Runnable tick=new Runnable(){public void run(){
        if(!running)return;
        long t=now();
        if(room){
            media.refreshRoom();
            if((mic==ON||mic==WARM)&&t-lastFrame>4500)micError(generation,"未获得新音频，请重启检测");
            info=clients.get()==0?"等待接收端配对":clients.get()+" 台接收端在线";
        }else{
            if(online && t-lastSeen>7500){online=false;info="连接中断，正在重试";stopPlay();alert(6);}
            while(!reviews.isEmpty() && t-reviews.getLast().start>=Clips.TTL)reviews.removeLast();
            if(repeats>0&&t>=repeatAt&&t-lastNotify>3500){
                notices.notify(12,note(2,LABEL[pending]));repeats--;repeatAt=t+12000;
            }
        }
        int value=mic*10+(online?1:0);
        if(value!=mode){mode=value;foreground();}
        main.postDelayed(this,600);
    }};
    @Override public IBinder onBind(Intent i){return null;}
    @Override public int onStartCommand(Intent intent,int flags,int id){
        String action=intent==null?"":intent.getAction();
        if((ACTION+"stop").equals(action)){stopSelf();return START_NOT_STICKY;}
        if((ACTION+"revokeVideo").equals(action)){
            if(running&&room)media.revokeCamera();
            else if(!running)stopSelf();
            return START_NOT_STICKY;
        }
        if(running)return START_NOT_STICKY;
        boolean personal=(ACTION+"privateRoom").equals(action)||(ACTION+"privateMobile").equals(action);
        room=(ACTION+"room").equals(action)||(ACTION+"privateRoom").equals(action);
        if(!room&&!personal&&!(ACTION+"client").equals(action)){stopSelf();return START_NOT_STICKY;}
        address=intent.getStringExtra("address");
        String suppliedPin=intent.getStringExtra("pin");
        String previousMediaCode=intent.getStringExtra("previousMediaCode");
        boolean resumeLocalRoom=room&&!personal&&suppliedPin!=null&&suppliedPin.matches("[0-9]{20}")
            &&previousMediaCode!=null&&previousMediaCode.matches("[0-9]{20}");
        pin=room?(resumeLocalRoom?suppliedPin:Wire.code()):suppliedPin;
        if(resumeLocalRoom)media.roomCode=previousMediaCode;
        try{
            if(personal){
                privateLink=PrivateLink.restore(this, room);
                if(privateLink==null)throw new IOException("No private configuration");
                address=privateLink.host;
            }else{
                prepareDirectPair(resumeLocalRoom);
            }
            channels();foreground();
            power=getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"moonbell:link");
            power.acquire();
            WifiManager wm=(WifiManager)getApplicationContext().getSystemService(WIFI_SERVICE);
            if(wm!=null){
                wifi=wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,"moonbell:link");
                wifi.acquire();
            }
            problem=""; running=true;live=this;
            log(room?"已启动 · 麦克风关闭":"开始连接卧室端");
            if(room&&personal){
                relayLoop("alert",this::peer);
                relayLoop("media",media::handlePrivate);
                relayLoop("media",media::handlePrivate);
            }
            else if(room){new Thread(this::serve,"room").start();media.host();}
            else new Thread(this::connect,"link").start();
            main.post(tick);
        }catch(Exception e){problem="启动失败，请检查系统权限 · "+e.getClass().getSimpleName();stopSelf();}
        return START_NOT_STICKY;
    }
    private void prepareDirectPair(boolean suppliedRoomCodes){
        try{
            PairMemory saved=PairMemory.read(this,room);
            if(room){
                if(saved!=null&&!suppliedRoomCodes){
                    pin=saved.pin;
                    media.roomCode=saved.mediaCode;
                }
                directPair=new PairMemory("",pin,media.roomCode);
                if(saved==null||suppliedRoomCodes)directPair.save(this,true);
            }else if(saved!=null&&saved.address.equals(address)&&saved.pin.equals(pin)){
                directPair=saved;
                media.setRemoteCode(saved.mediaCode);
            }
        }catch(Exception failure){
            log("无法读取或保存配对，可继续本次连接");
        }
    }
    void rememberDirectReceiver(){
        if(room||privateLink!=null||!wasUp)return;
        String mediaCode=media.remoteCode();
        if(directPair!=null&&directPair.mediaCode.equals(mediaCode))return;
        PairMemory current=new PairMemory(address,pin,mediaCode);
        try{
            current.save(this,false);
            directPair=current;
        }catch(Exception failure){
            log("本次配对未能保存");
        }
    }
    @Override public void onDestroy(){
        running=false;generation++;
        clips.set(false);stopPlay();
        media.shutdown();
        main.removeCallbacksAndMessages(null);
        if(live==this)live=null;
        try{if(server!=null)server.close();}catch(Exception ignored){}
        synchronized(sockets){for(Socket s:sockets)try{s.close();}catch(Exception ignored){}}
        pool.shutdownNow();
        if(power!=null&&power.isHeld())power.release();
        if(wifi!=null&&wifi.isHeld())wifi.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        if(notices!=null){notices.cancel(11);notices.cancel(12);}
        super.onDestroy();
    }
    void serve(){
        try(ServerSocket ss=new ServerSocket()){
            server=ss;
            if(!running)return;
            ss.setReuseAddress(true);ss.bind(new InetSocketAddress(Wire.PORT),6);
            while(running){
                Socket s=ss.accept();
                if(!running||!Wire.allowed(s.getInetAddress())||sockets.size()>=6){s.close();continue;}
                sockets.add(s);pool.execute(()->peer(s));
            }
        }catch(Exception e){if(running)main.post(()->{if(running){problem="无法开启连接，请结束后重试";stopSelf();}});}
    }
    private interface PrivateSession { void serve(Socket socket, Wire wire)throws Exception; }
    private void relayLoop(String channel,PrivateSession session){
        new Thread(()->{
            while(running){
                Socket base=new Socket();
                sockets.add(base);
                try(Socket raw=base;Socket tunnel=privateLink.open(channel,raw)){
                    if(!running)break;
                    Wire wire=new Wire(tunnel,privateLink.secret,true,"moonbell:private:1:"+channel);
                    privateLink.authorize(wire,channel);
                    session.serve(tunnel,wire);
                }catch(Exception ignored){
                    if(running)try{Thread.sleep(650);}catch(InterruptedException stop){return;}
                }finally{sockets.remove(base);}
            }
        },"moonbell-relay-"+channel).start();
    }
    void peer(Socket s){
        try(Socket close=s){peer(s,new Wire(s,pin,true));}
        catch(Exception ignored){}
        finally{sockets.remove(s);}
    }
    private void peer(Socket s,Wire w)throws Exception{
        boolean auth=false;
        try{
            while(running){
                long[] msg=w.receive();
                if(msg[0]!=1)break;
                if(!auth){clients.incrementAndGet();auth=true;log("接收端已连接");}
                long[] a=state(msg[4],msg[1],msg[2]);
                byte[] piece=msg[3]==0?null:clips.get(msg[3],now());
                a[5]=(clips.enabled()?1:0)+(piece==null?0:2);
                w.send(a);
                if(piece!=null)w.sendClip(piece);
            }
        }finally{
            if(auth){clients.decrementAndGet();log("一台接收端离线");}
        }
    }
    Socket dial(Socket socket,String channel,int port)throws Exception{
        if(privateLink!=null)return privateLink.open(channel,socket);
        InetAddress target=Wire.parse(address);
        if(target==null)throw new IOException("Invalid LAN address");
        socket.connect(new InetSocketAddress(target,port),4000);
        return socket;
    }
    Wire remoteWire(Socket socket,String channel,String legacyKey,String legacyScope)throws Exception{
        if(privateLink==null)return new Wire(socket,legacyKey,false,legacyScope);
        Wire wire=new Wire(socket,privateLink.secret,false,"moonbell:private:1:"+channel);
        privateLink.authorize(wire,channel);
        return wire;
    }
    void connect(){
        while(running){
            Socket s=new Socket();sockets.add(s);
            try(Socket raw=s;Socket connection=dial(raw,"alert",Wire.PORT)){
                Wire w=remoteWire(connection,"alert",pin,"moonbell:1");
                while(running){
                    long requested=request;
                    w.send(1,received,confirmed,requested,cursor,0);
                    long[] update=w.receive();
                    if(!running)return;
                    main.post(()->apply(update));
                    if(requested>0){
                        byte[] audio=(update[5]&2)!=0?w.readClip():null;
                        if(running)main.post(()->play(requested,audio));
                        else if(audio!=null)Arrays.fill(audio,(byte)0);
                    }
                    Thread.sleep(update[1]==0?850:240);
                }
            }catch(Exception ex){
                if(!running)return;
                if(!online)info=privateLink!=null?(privateLink.connection.isEmpty()?"重试中 · 检查中继与网络":privateLink.connection):
                    wasUp?"连接中断，正在重试":"重试中 · 核对地址、配对码和网络";
                try{Thread.sleep(1500);}catch(InterruptedException e){return;}
            }finally{sockets.remove(s);}
        }
    }
    void apply(long[] update){
        if(!running)return;
        boolean fresh=!online;
        int old=mic;
        if(fresh){
            log(wasUp?"连接已恢复":"配对成功");
            if(pending==6){repeats=0;pending=0;notices.cancel(12);}
        }
        online=wasUp=true;lastSeen=now();info="已连接卧室端";
        if(fresh)rememberDirectReceiver();
        if(epoch!=update[4]){epoch=update[4];confirmed=received=cursor=0;reviews.clear();}
        clipOn=(update[5]&1)!=0;
        if(!clipOn){reviews.clear();if(player!=null)stopPlay();}
        mic=(int)update[3];
        if(mic==BAD && (fresh||old!=BAD)) alert(7);
        if(mic==OFF && (old==ON||old==WARM)) alert(8);
        if(mic==ON && (pending==7||pending==8)){pending=0;repeats=0;notices.cancel(12);}
        if(update[0]>cursor){
            cursor=update[0];
            if(update[1]==0){log("有过期事件，未重发提醒");return;}
            received=cursor;
            if(clipOn&&update[1]>=1&&update[1]<=3){
                reviews.addFirst(new Review(received,(int)update[1],update[2]));
                while(reviews.size()>3)reviews.removeLast();
            }
            if(update[2]<20000)alert((int)update[1]);
            else log("历史事件 · "+LABEL[(int)update[1]]+" · 未重发振动");
        }
    }
    void stopMic(){
        generation++;mic=OFF;db=noise=-100;error="";clips.set(false);
        media.liveAudio.setRoomAllowed(false);
        foreground();log("已主动关闭麦克风");
    }
    void micError(int gen,String text){
        if(!running||gen!=generation)return;
        generation++;mic=BAD;error=text;log(text);clips.set(false);foreground();
        media.liveAudio.setRoomAllowed(false);
    }
    void beginMic(){
        if(!running||!room||mic==ON||mic==WARM)return;
        int gen=++generation;error="";lastFrame=now();mic=WARM;
        try{foreground();}catch(Exception e){micError(gen,"请在前台授权麦克风后重试");return;}
        log("开始校准底噪");
        new Thread(()->capture(gen),"audio").start();
    }
    private void capture(int gen){
        AudioRecord rec=null;
        short[] pcm=new short[Detector.FRAME];
        try{
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
            int min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
            if(min<=0)throw new IOException();
            rec=new AudioRecord(MediaRecorder.AudioSource.MIC,16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(min*2,6400));
            rec.startRecording();
            if(rec.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING)throw new IOException();
            Detector detector=new Detector();
            while(running && gen==generation){
                int pos=0;
                while(pos<pcm.length){
                    int n=rec.read(pcm,pos,pcm.length-pos);
                    if(n<=0)throw new IOException();
                    pos+=n;
                }
                if(gen!=generation||!running)break;
                lastFrame=now();
                if(media.suppressesDetection()){
                    Arrays.fill(pcm,(short)0);
                    media.liveAudio.offer(pcm);
                    detector.clearRun();
                    clips.feed(pcm,lastFrame);
                    continue;
                }
                int result=detector.feed(pcm,sensitivity-1);
                if(gen==generation)media.liveAudio.offer(pcm);
                if(gen==generation)clips.feed(pcm,lastFrame);
                db=(int)detector.level;noise=(int)detector.floor;
                Arrays.fill(pcm,(short)0);
                if(result<0)throw new IOException();
                if(detector.frame==101)main.post(()->{if(running&&gen==generation){mic=ON;log("已开始检测");}});
                if(result>0)main.post(()->{if(running&&gen==generation&&!media.suppressesDetection())event(result);});
            }
        }catch(Exception ex){main.post(()->micError(gen,"麦克风不可用或持续无数据，请重试"));}
        finally{
            Arrays.fill(pcm,(short)0);
            if(rec!=null){try{rec.stop();}catch(Exception ignored){}rec.release();}
        }
    }
}
