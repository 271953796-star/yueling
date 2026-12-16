package home.moonbell;
import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.provider.Settings;
import android.text.*;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.util.*;

public final class Home extends Activity {
    static final int BG=0xff101628, PANEL=0xff1b2540, SOFT=0xff273553, WHITE=0xfff2f5ff,
        MUTED=0xffb7c5de, MINT=0xff8ce1ce, GOLD=0xffffd697, RED=0xffffab9d;
    final Handler h=new Handler(Looper.getMainLooper());
    LinearLayout page;
    ScrollView scroll;
    TextView status,caption,history,details,measure,warning,playing;
    TextView[] listens=new TextView[3];
    TextView mic,toggle,sense,test,call,ack;
    ProgressBar bar;
    TextView roomVoice,roomCamera,roomMediaStatus,viewButton,viewStatus,voiceButton,voiceStatus;
    TextView roomListen,listenButton,listenStatus;
    ImageView viewImage;
    Bitmap displayedFrame;
    private TextView privateStatus,approvePair,inviteButton;
    private TextView copyInvite;
    private ImageView inviteImage;
    EditText ip,code;
    int screen;
    Bell shown;
    long lastAddr;
    boolean starting;
    Runnable permitted;
    int d(int n){return Math.round(getResources().getDisplayMetrics().density*n);}
    GradientDrawable box(int color,int round){
        GradientDrawable g=new GradientDrawable();g.setColor(color);g.setCornerRadius(d(round));return g;
    }
    void add(LinearLayout host,View v,int margin){
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.topMargin=d(margin);host.addView(v,p);
    }
    TextView text(LinearLayout host,String line,int size,int color,boolean bold,int margin){
        TextView v=new TextView(this);v.setText(line);v.setTextColor(color);v.setTextSize(size);
        if(bold)v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setLineSpacing(d(3),1);v.setIncludeFontPadding(false);
        add(host,v,margin);return v;
    }
    LinearLayout card(){
        LinearLayout layout=new LinearLayout(this);layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackground(box(PANEL,21));layout.setPadding(d(18),d(17),d(18),d(18));add(page,layout,15);return layout;
    }
    TextView button(LinearLayout host,String name,int c,Runnable action){
        TextView v=text(host,name,16,(c==SOFT||c==PANEL)?WHITE:BG,true,12);
        v.setGravity(Gravity.CENTER);v.setMinHeight(d(51));v.setPadding(d(10),d(12),d(10),d(12));
        v.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x336f91ce),box(c,15),null));
        v.setOnClickListener(x->action.run());v.setFocusable(true);return v;
    }
    EditText input(LinearLayout host,String hint,int len,boolean dotted){
        EditText f=new EditText(this);f.setHint(hint);f.setTextSize(18);f.setSingleLine();
        f.setInputType(dotted?InputType.TYPE_CLASS_PHONE:InputType.TYPE_CLASS_NUMBER);
        f.setFilters(new InputFilter[]{new InputFilter.LengthFilter(len)});
        f.setBackground(box(BG,12));f.setPadding(d(13),d(13),d(13),d(13));
        f.setHintTextColor(MUTED);f.setTextColor(WHITE);f.setSaveEnabled(false);
        f.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        add(host,f,9);return f;
    }
    void toast(String msg){Toast.makeText(this,msg,Toast.LENGTH_LONG).show();}
    void head(String right){
        page.removeAllViews();scroll.scrollTo(0,0);
        TextView label=text(page,"月 铃     /     "+right,15,MINT,true,2);
        label.setCompoundDrawablesWithIntrinsicBounds(R.drawable.status,0,0,0);
        label.setCompoundDrawablePadding(d(10));label.setGravity(Gravity.CENTER_VERTICAL);
    }
    void intro(){
        shown=null;screen=0;head("家庭声音提醒");
        text(page,"今晚，谁来听？",30,WHITE,true,35);
        text(page,"两部手机安装同一个应用，分别选择角色。",15,MUTED,false,9);
        LinearLayout a=card();
        text(a,"01    放在卧室",20,GOLD,true,0);
        text(a,"先配对，再由你开启麦克风。回听可选，默认不保留片段。",15,MUTED,false,8);
        button(a,"创建卧室端",GOLD,()->notifications(()->start(true,"","")));
        PairMemory roomPair=readDirectPair(true);
        if(roomPair==null)button(a,"导入旧版卧室端配对",SOFT,this::restoreRoomCodes);
        else button(a,"更换卧室端配对码",SOFT,()->forgetDirectPair(true));
        LinearLayout b=card();
        text(b,"02    随身携带",20,MINT,true,0);
        text(b,"接收振动提醒，按需听取短片段。可以有多位接收人。",15,MUTED,false,8);
        PairMemory receiverPair=readDirectPair(false);
        if(receiverPair!=null){
            button(b,"连接已配对卧室",MINT,
                ()->notifications(()->start(false,receiverPair.address,receiverPair.pin)));
            button(b,"忘记已配对卧室",SOFT,()->forgetDirectPair(false));
        }
        button(b,receiverPair==null?"连接卧室端":"连接其他卧室",MINT,this::join);
        button(page,"个人外网连接",GOLD,this::privateMenu);
        if(!Bell.problem.isEmpty())text(page,Bell.problem,14,RED,false,16);
        text(page,"声音不能确认清醒或安全。请始终安排成年人在家照看，使用前告知家人。",14,MUTED,false,24);
        text(page,"月铃  0.4.2   ·   试用版",12,MUTED,false,16);
    }
    private PairMemory readDirectPair(boolean room){
        try{return PairMemory.read(this,room);}
        catch(Exception unavailable){return null;}
    }
    private void forgetDirectPair(boolean room){
        String title=room?"更换卧室端配对码？":"忘记已配对卧室？";
        String explanation=room?"下次启动会生成新码。旧配对的设备将无法再连接。":"将从此手机清除已保存的卧室地址和配对码。";
        new AlertDialog.Builder(this).setTitle(title).setMessage(explanation)
            .setNegativeButton("取消",null).setPositiveButton("确认",(dialog,which)->{
                if(PairMemory.forget(this,room))intro();
                else toast("无法清除配对，请重试");
            }).show();
    }
    private void privateMenu(){
        screen=3;
        head("个人外网连接");
        LinearLayout setup=card();
        text(setup,"卧室端",19,GOLD,true,0);
        text(setup,"首次使用请导入你自己的中继配置。",14,MUTED,false,8);
        button(setup,"启动卧室端",GOLD,()->openPrivate(true));
        button(setup,"从文件导入中继配置",SOFT,()->{
            Intent picker=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
            try{startActivityForResult(picker,30);}
            catch(ActivityNotFoundException error){toast("找不到系统文件选择器，可改为粘贴配置");}
        });
        LinearLayout receiver=card();
        text(receiver,"随身端",19,MINT,true,0);
        button(receiver,"启动已绑定的连接",MINT,()->openPrivate(false));
        button(receiver,"扫描卧室端二维码",SOFT,this::scanForRoom);
        button(receiver,"输入配对字符串",PANEL,()->importPrompt(false));
        button(page,"返回",PANEL,this::intro);
    }
    private void openPrivate(boolean room){
        try{
            if(PrivateLink.restore(this,room)!=null){startPrivate(room);return;}
            if(room)importPrompt(true);
            else scanForRoom();
        }catch(Exception error){toast("无法读取个人连接，检查设备的安全存储");}
    }
    private void importPrompt(boolean room){
        LinearLayout fields=new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(d(24),d(6),d(24),d(6));
        EditText field=input(fields,room?"粘贴 mb-host 中继配置":"粘贴 mb-join 配对字符串",520,false);
        field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(room?"导入中继配置":"导入配对邀请")
            .setView(fields).setPositiveButton("导入",null).setNegativeButton("取消",null).create();
        dialog.setOnShowListener(event->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            if(importPrivate(room,field.getText().toString()))dialog.dismiss();
            else field.setError("检查配置是否完整，或先解除旧设置");
        }));
        dialog.show();
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==31){
            if(result==RESULT_OK&&data!=null){
                String invitation=data.getStringExtra(PairScanner.INVITATION);
                if(invitation==null||!importPrivate(false,invitation))toast("无法导入该配对邀请");
            }
            return;
        }
        if(request!=30||result!=RESULT_OK||data==null||data.getData()==null)return;
        try(java.io.InputStream input=getContentResolver().openInputStream(data.getData())){
            if(input==null)throw new java.io.IOException();
            byte[] bytes=new byte[1025];
            int used=0;
            while(used<bytes.length){
                int count=input.read(bytes,used,bytes.length-used);
                if(count<=0)break;
                used+=count;
            }
            if(used==bytes.length||!importPrivate(true,new String(bytes,0,used,java.nio.charset.StandardCharsets.UTF_8)))
                toast("无法导入，请选择月铃中继配置文件");
            java.util.Arrays.fill(bytes,(byte)0);
        }catch(Exception error){toast("无法读取中继配置文件");}
    }
    private boolean importPrivate(boolean room,String value){
        try{
            PrivateLink.importCode(this,value,room);
            startPrivate(room);
            return true;
        }catch(Exception error){return false;}
    }
    private void scanForRoom(){
        startActivityForResult(new Intent(this,PairScanner.class),31);
    }
    private void startPrivate(boolean room){
        notifications(()->start(room,"","",true));
    }
    void join(){
        screen=1;head("接收端");
        text(page,"连接卧室手机",27,WHITE,true,27);
        LinearLayout box=card();
        text(box,"卧室端 IPv4 地址",15,MINT,true,0);
        ip=input(box,"输入卧室端的 IPv4",15,true);
        text(box,"卧室端本次配对码",15,MINT,true,16);
        code=input(box,"20 位数字，无需空格",20,false);
        button(box,"开始连接",MINT,()->{
            String a=ip.getText().toString().trim(),c=code.getText().toString();
            if(Wire.parse(a)==null){toast("请核对内网或 Tailscale 的 IPv4 地址");return;}
            if(!c.matches("[0-9]{20}")){toast("请输入卧室手机显示的 20 位配对码");return;}
            notifications(()->start(false,a,c));
        });
        text(page,"跨网使用",17,GOLD,true,21);
        text(page,"两台手机的 Tailscale 均需在线并加入同一私有网络。请填卧室手机在 Tailscale 中的 100 开头地址。家庭直连时，填卧室手机的内网地址即可。",15,MUTED,false,8);
        button(page,"返回",PANEL,this::intro);
    }
    void notifications(Runnable ok){
        if(starting)return;
        if(Build.VERSION.SDK_INT>=33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED){
            permitted=ok;requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},1);
        }else ok.run();
    }
    void start(boolean room,String a,String c){
        start(room,a,c,false);
    }
    void start(boolean room,String a,String c,boolean personal){
        start(room,a,c,personal,null);
    }
    private void restoreRoomCodes(){
        LinearLayout fields=new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(d(24),d(6),d(24),d(6));
        EditText oldPin=input(fields,"原卧室端配对码",24,false);
        EditText oldMedia=input(fields,"原卧室端远程控制码",24,false);
        for(EditText field:new EditText[]{oldPin,oldMedia})
            field.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("沿用卧室端配对")
            .setView(fields).setPositiveButton("启动",null).setNegativeButton("取消",null).create();
        dialog.setOnShowListener(ignored->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String pin=oldPin.getText().toString().replace(" ","");
            String mediaCode=oldMedia.getText().toString().replace(" ","");
            if(!pin.matches("[0-9]{20}")){oldPin.setError("请输入原配对码的 20 位数字");return;}
            if(!mediaCode.matches("[0-9]{20}")){oldMedia.setError("请输入原控制码的 20 位数字");return;}
            dialog.dismiss();
            notifications(()->start(true,"",pin,false,mediaCode));
        }));
        dialog.show();
    }
    private void start(boolean room,String a,String c,boolean personal,String previousMediaCode){
        if(starting||Bell.live!=null)return;
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(page.getWindowToken(),0);
        starting=true;
        String role=personal?(room?"privateRoom":"privateMobile"):(room?"room":"client");
        Intent request=new Intent(this,Bell.class).setAction(Bell.ACTION+role).putExtra("address",a).putExtra("pin",c);
        if(previousMediaCode!=null)request.putExtra("previousMediaCode",previousMediaCode);
        try{startForegroundService(request);}
        catch(Exception ex){toast("无法启动服务，请检查权限");starting=false;}
        h.postDelayed(()->{starting=false;if(Bell.live==null&&!Bell.problem.isEmpty())toast(Bell.problem);},1500);
    }
    @Override public void onRequestPermissionsResult(int n,String[] p,int[] r){
        super.onRequestPermissionsResult(n,p,r);
        Runnable next=permitted;permitted=null;
        if(r.length>0 && r[0]==PackageManager.PERMISSION_GRANTED){if(next!=null)next.run();}
        else toast(n==1?"请在系统应用设置中允许月铃通知":n==3||n==5?"未授权摄像头":"未授权麦克风，无法采集声音");
    }
    void mic(Bell b){
        if(b.mic==Bell.ON||b.mic==Bell.WARM){b.stopMic();return;}
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
            permitted=b::beginMic;requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},2);
        }else b.beginMic();
    }
    void toggle(Bell b){
        if(b.clips.enabled()){b.clips.set(false);b.log("已清空并停用回听");return;}
        new AlertDialog.Builder(this).setTitle("允许配对手机回听？")
        .setMessage("请先告知家人并获得同意。每次声音触发时，截取前 2 秒和后 4 秒。任何已配对的接收人均可点播。片段最多保留 2 分钟，关闭时清空。")
        .setNegativeButton("取消",null).setPositiveButton("本次开启",(x,i)->{
            if(Bell.live==b && b.mic==Bell.ON){b.clips.set(true);b.log("已开启本次回听");}
        }).show();
    }
    private void permitCamera(Bell b,int minutes){
        Runnable turnOn=()->{if(Bell.live==b)b.media.allowCamera(minutes);};
        if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED){
            permitted=turnOn;
            requestPermissions(new String[]{Manifest.permission.CAMERA},3);
        }else turnOn.run();
    }
    private void setCameraWindow(Bell b){
        if(b.media.cameraUntil>Bell.now()){b.media.revokeCamera();return;}
        new AlertDialog.Builder(this).setTitle("临时允许远程查看")
            .setMessage("请让家中照看者知情。只有持本次控制码的人可以查看，每次最多 45 秒，可随时停止。")
            .setPositiveButton("60 分钟",(dialog,which)->permitCamera(b,60))
            .setNeutralButton("15 分钟",(dialog,which)->permitCamera(b,15))
            .setNegativeButton("取消",null).show();
    }
    private void controlCode(Bell b){
        LinearLayout fields=new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(d(24),d(6),d(24),d(6));
        EditText field=input(fields,"卧室端显示的 20 位控制码",24,false);
        field.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("输入卧室端控制码")
            .setView(fields).setPositiveButton("确认",null).setNegativeButton("取消",null).create();
        dialog.setOnShowListener(ignored->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String credential=field.getText().toString().replace(" ","");
            if(!credential.matches("[0-9]{20}")){field.setError("请输入完整的 20 位数字");return;}
            b.media.setRemoteCode(credential);
            dialog.dismiss();
        }));
        dialog.show();
    }
    private void addRoomMedia(Bell b){
        LinearLayout mediaCard=card();
        text(mediaCard,"远程喊话和视频",19,GOLD,true,0);
        roomMediaStatus=text(mediaCard,"",14,MUTED,false,9);
        if(b.privateLink==null){
            text(mediaCard,b.media.roomCode.replaceAll("(.{4})(?!$)","$1 "),17,WHITE,true,10).setTypeface(Typeface.MONOSPACE);
            text(mediaCard,"上面是本次控制码。只给获准喊话或查看的家人。",13,MUTED,false,8);
        }else text(mediaCard,"只对已绑定的随身手机开放。",13,MUTED,false,8);
        roomVoice=button(mediaCard,"允许远程喊话",SOFT,()->{
            if(b.media.voiceAllowed){b.media.allowVoice(false);return;}
            new AlertDialog.Builder(this).setTitle("允许远程喊话")
                .setMessage("持本次控制码的人可通过这部手机扬声器喊话。可随时关闭。")
                .setPositiveButton("允许",(dialog,which)->b.media.allowVoice(true))
                .setNegativeButton("取消",null).show();
        });
        roomCamera=button(mediaCard,"临时允许查看",GOLD,()->setCameraWindow(b));
        roomListen=button(mediaCard,"临时允许听音",SOFT,()->{
            if(b.media.liveAudio.allowed()){
                b.media.liveAudio.setRoomAllowed(false);
                b.log("已关闭实时听音");
                return;
            }
            new AlertDialog.Builder(this).setTitle("临时允许听卧室声音？")
                .setMessage("请让在场家人知情。已配对的随身手机在本次视频授权期内可主动听音。关闭视频、声音检测或本授权可停止传音。")
                .setNegativeButton("取消",null).setPositiveButton("允许",(dialog,which)->{
                    if(Bell.live==b&&b.mic==Bell.ON&&b.media.cameraUntil>Bell.now()){
                        b.media.liveAudio.setRoomAllowed(true);
                        b.log("已临时允许实时听音");
                    }
                }).show();
        });
        text(mediaCard,"听音需先开启声音检测和临时视频授权。",13,MUTED,false,7);
    }
    private void addReceiverMedia(Bell b){
        LinearLayout mediaCard=card();
        text(mediaCard,"远程喊话和视频",19,GOLD,true,0);
        if(b.privateLink==null)button(mediaCard,"设置卧室端控制码",SOFT,()->controlCode(b));
        voiceButton=button(mediaCard,"按住喊话 · 松开发送",MINT,()->{});
        voiceButton.setOnTouchListener((v,event)->{
            switch(event.getActionMasked()){
                case MotionEvent.ACTION_DOWN:
                    if(!v.isEnabled())return false;
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
                        permitted=()->toast("麦克风已授权，请重新按住喊话");
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},4);
                    }else{
                        b.stopPlay();
                        b.media.startSpeaking();
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    b.media.finishSpeaking();
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                    v.performClick();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    b.media.cancelSpeech();
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                    return true;
                default: return true;
            }
        });
        voiceStatus=text(mediaCard,"",14,MUTED,false,8);
        viewButton=button(mediaCard,"查看卧室画面",GOLD,b.media::toggleWatching);
        viewStatus=text(mediaCard,"",14,MUTED,false,8);
        listenButton=button(mediaCard,"听卧室声音",SOFT,b.media::toggleListening);
        listenStatus=text(mediaCard,"",13,MUTED,false,7);
        viewImage=new ImageView(this);
        viewImage.setContentDescription("卧室实时画面");
        viewImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        viewImage.setBackground(box(BG,12));
        LinearLayout.LayoutParams frame=new LinearLayout.LayoutParams(-1,d(240));
        frame.topMargin=d(12);
        mediaCard.addView(viewImage,frame);
        displayedFrame=null;
        show(viewImage,false);
    }
    private void privatePairCard(Bell b){
        LinearLayout pair=card();
        text(pair,"外网设备绑定",19,GOLD,true,0);
        privateStatus=text(pair,"",14,MUTED,false,8);
        inviteButton=button(pair,"生成配对二维码",MINT,()->{
            try{
                String code=b.privateLink.invite();
                inviteImage.setImageBitmap(PairScanner.render(code));
                show(inviteImage,true);
            }catch(Exception error){toast("无法生成二维码");}
        });
        inviteImage=new ImageView(this);
        inviteImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        inviteImage.setContentDescription("一次性配对二维码");
        pair.addView(inviteImage,new LinearLayout.LayoutParams(-1,d(260)));
        show(inviteImage,false);
        copyInvite=button(pair,"复制本次配对字符串",SOFT,()->{
            String invitation=b.privateLink.currentInvitation();
            if(invitation.isEmpty()){toast("请先生成有效的配对二维码");return;}
            ClipData clip=ClipData.newPlainText("月铃配对邀请",invitation);
            PersistableBundle hints=new PersistableBundle();
            hints.putBoolean("android.content.extra.IS_SENSITIVE",true);
            clip.getDescription().setExtras(hints);
            getSystemService(android.content.ClipboardManager.class).setPrimaryClip(clip);
            toast("已复制两分钟内有效的邀请，请私下交给随身手机");
        });
        show(copyInvite,false);
        approvePair=button(pair,"",GOLD,()->{
            String candidate=b.privateLink.pending;
            String code=b.privateLink.fingerprint();
            if(code.isEmpty())return;
            new AlertDialog.Builder(this).setTitle("绑定这台随身手机？")
                .setMessage("请确认对方月铃显示的验证码是 "+code+"。")
                .setNegativeButton("取消",null)
                .setPositiveButton("确认绑定",(dialog,which)->{
                    try{if(!b.privateLink.approve(candidate))toast("配对已过期，请重新扫码");}
                    catch(Exception error){toast("未能保存设备绑定");}
                }).show();
        });
        button(pair,"解除绑定并结束服务",PANEL,()->new AlertDialog.Builder(this)
            .setTitle("解除旧设备？").setMessage("旧设备会断开。需要新二维码才能重新绑定。")
            .setNegativeButton("取消",null).setPositiveButton("解除",(dialog,which)->{
                try{
                    b.privateLink.resetRoom();
                    stopService(new Intent(this,Bell.class));
                }catch(Exception error){toast("解除失败，请重试");}
            }).show());
    }
    void active(Bell b){
        shown=b;screen=2;lastAddr=0;head(b.room?"卧室端":"接收端");
        LinearLayout top=card();
        status=text(top,"",23,WHITE,true,0);
        caption=text(top,"",15,MUTED,false,8);
        warning=text(top,"",14,RED,false,7);
        if(b.room){
            measure=text(top,"",13,MUTED,false,10);
            bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
            bar.setMax(80);bar.setProgressTintList(android.content.res.ColorStateList.valueOf(MINT));add(top,bar,8);
            if(b.privateLink!=null){
                privatePairCard(b);
                details=null;
            }else{
            LinearLayout pair=card();
            text(pair,"本次配对码     /     仅给可信家人",13,MINT,true,0);
            String pin=b.pin.replaceAll("(.{4})(?!$)","$1 ");
            TextView num=text(pair,pin,19,WHITE,true,8);num.setTypeface(Typeface.MONOSPACE);
            details=text(pair,"",15,WHITE,false,12);
            text(pair,"跨网填 Tailscale 中卧室机的 100 段地址。停止本次服务后配对码失效。",13,MUTED,false,9);
            }
            test=button(page,"发送测试提醒",MINT,()->b.event(5));
            mic=button(page,"开启声音检测",GOLD,()->mic(b));
            toggle=button(page,"开启短片段回听",SOFT,()->toggle(b));
            sense=button(page,"",PANEL,()->{b.sensitivity=(b.sensitivity+1)%3;});
            call=button(page,"叫爸爸",GOLD,()->b.event(4));call.setTextSize(23);call.setMinHeight(d(72));
            addRoomMedia(b);
        }else{
            details=text(top,"",14,MUTED,false,8);
            if(b.privateLink!=null)text(top,"配对验证码  "+b.privateLink.fingerprint(),14,MINT,true,10);
            ack=button(page,"我已看到",MINT,b::acknowledge);
            LinearLayout list=card();
            text(list,"回听这次声音",19,GOLD,true,0);
            playing=text(list,"",14,MUTED,false,7);
            for(int i=0;i<3;i++){
                final int k=i;
                listens[i]=button(list,"",SOFT,()->{
                    Object tag=listens[k].getTag();
                    if(tag instanceof Long && b.online)b.ask((Long)tag);
                });
            }
            button(list,"停止播放",SOFT,b::stopPlay);
            text(list,"使用媒体音量，建议戴耳机。点播才传输，最长保留 2 分钟。",13,MUTED,false,8);
            addReceiverMedia(b);
            button(page,"系统通知设置",SOFT,()->{
                try{startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,getPackageName()));}
                catch(Exception e){toast("请到系统设置查看月铃的通知权限");}
            });
        }
        LinearLayout rec=card();text(rec,"本次记录",16,WHITE,true,0);
        history=text(rec,"",14,MUTED,false,10);history.setLineSpacing(d(6),1);
        text(page,"可能漏掉安静醒来或轻声呼叫。设备、网络和省电策略都可能中断提醒。",13,MUTED,false,19);
        button(page,"结束并更换角色",PANEL,()->new AlertDialog.Builder(this).setTitle("结束本次服务？")
            .setMessage(b.room?"将停止检测，清除短片段并断开连接。":"本机将停止接收提醒。")
            .setNegativeButton("取消",null).setPositiveButton("结束",(v,i)->stopService(new Intent(this,Bell.class))).show());
    }
    static void show(View v,boolean yes){v.setVisibility(yes?View.VISIBLE:View.GONE);}
    static void enable(TextView v,boolean yes){v.setEnabled(yes);v.setAlpha(yes?1f:.48f);}
    void refresh(Bell b){
        boolean linked=b.room?b.clients.get()>0:b.online;
        status.setText(b.room?b.info:(linked?"已连接卧室端":"尚未连接"));
        status.setTextColor(linked?MINT:GOLD);
        caption.setText(b.room||linked?Bell.MIC[b.mic]:b.info);
        history.setText(b.history());
        if(b.room){
            warning.setText(b.error);show(warning,!b.error.isEmpty());
            long now=Bell.now();
            if(details!=null&&(now-lastAddr>4000||lastAddr==0)){lastAddr=now;details.setText(Wire.addresses());}
            if(b.privateLink!=null){
                boolean bound=b.privateLink.isBound(),inviting=now<b.privateLink.pairUntil;
                privateStatus.setText(bound?"已绑定一台随身手机":inviting?"请用随身机扫码并核对验证码":"尚未绑定");
                show(inviteButton,!bound);
                show(copyInvite,inviting&&!bound);
                show(approvePair,inviting&&!b.privateLink.pending.isEmpty()&&!bound);
                approvePair.setText("确认随身机验证码 "+b.privateLink.fingerprint());
                if(!inviting||bound){inviteImage.setImageDrawable(null);show(inviteImage,false);}
            }
            boolean detecting=b.mic==Bell.ON||b.mic==Bell.WARM;
            String reply=b.latest==0?"先发送一次测试提醒":"最近 #"+b.latest+"  ·  "+(b.checked==b.latest?"有人已确认":b.delivered==b.latest?"接收端已回执":"等待回执");
            measure.setText(reply+(detecting?"\n电平 "+b.db+" dBFS     底噪 "+b.noise+" dBFS":""));
            show(bar,detecting);bar.setProgress(Math.min(80,Math.max(0,b.db+80)));
            mic.setText(detecting?"关闭声音检测":"开启声音检测");
            toggle.setText(b.clips.enabled()?"回听已开 · 关闭并清除":"开启短片段回听");
            show(toggle,b.mic==Bell.ON);show(sense,detecting);
            sense.setText("灵敏度  ·  "+Bell.SENSE[b.sensitivity]+"    切换");
            enable(test,linked);enable(call,linked);
            boolean authorized=b.media.cameraUntil>now;
            String remaining=authorized?"还可查看 "+((b.media.cameraUntil-now+59999)/60000)+" 分钟":"视频已关闭";
            boolean mediaEnabled=b.privateLink!=null||b.media.hosting;
            String audioState=b.media.liveAudio.sending()?" · 实时声音传输中"
                :b.media.liveAudio.allowed()?" · 已允许听音":"";
            roomMediaStatus.setText(!mediaEnabled?"远程媒体连接尚未就绪":
                (b.media.cameraActive()?"摄像头使用中 · "+remaining:remaining)+audioState);
            roomVoice.setText(b.media.voiceAllowed?"关闭远程喊话":"允许远程喊话");
            roomCamera.setText(authorized?"立即关闭视频查看":"临时允许查看");
            enable(roomVoice,mediaEnabled);
            enable(roomCamera,mediaEnabled);
            roomListen.setText(b.media.liveAudio.allowed()?"立即关闭实时听音":"临时允许听音");
            enable(roomListen,mediaEnabled&&(b.media.liveAudio.allowed()||authorized&&b.mic==Bell.ON));
        }else{
            String warn=b.waiting();
            if(!b.noticeOk())warn+="  请检查通知权限和振动设置";
            warning.setText(warn.trim());show(warning,!warn.trim().isEmpty());
            details.setText(b.address+(linked?"   ·   最近响应 "+(Bell.now()-b.lastSeen)/1000+" 秒前":""));
            enable(ack,b.received>b.confirmed||!b.waiting().isEmpty());
            playing.setText(!b.playback.isEmpty()?b.playback:!linked?"等待连接":!b.clipOn?"请在卧室端开启检测和短片段回听":b.reviews.isEmpty()?"等待声音触发 · 测试按钮不录音":"最近的声音片段");
            int i=0;
            for(Bell.Review review:b.reviews){
                TextView v=listens[i++];long age=Bell.now()-review.start;
                boolean ready=age>=4300;
                show(v,true);v.setTag(review.id);
                v.setText((ready?"▶  ":"采集中  ")+review.label);
                enable(v,ready&&linked&&b.request==0);
            }
            while(i<3)show(listens[i++],false);
            boolean controls=linked&&b.media.hasRemoteCode();
            enable(voiceButton,controls);
            enable(viewButton,controls||b.media.watching);
            voiceStatus.setText(b.media.voiceStatus.isEmpty()?"每条最长 6 秒，松手后卧室端播放。":b.media.voiceStatus);
            viewButton.setText(b.media.watching?"停止查看":"查看卧室画面");
            viewStatus.setText(b.media.videoStatus.isEmpty()?"需要卧室端预先允许。每次最多 45 秒。":b.media.videoStatus);
            show(listenButton,b.media.watching);
            show(listenStatus,b.media.watching);
            enable(listenButton,b.media.watching&&b.media.liveAudio.canListen());
            listenButton.setText(b.media.liveAudio.listening()?"静音卧室声音":"听卧室声音");
            String listenNote=b.media.liveAudio.status;
            listenStatus.setText(listenNote.isEmpty()?"默认静音，听音需卧室端临时授权。":listenNote);
            Bitmap current=b.media.watching?b.media.bitmap:null;
            if(displayedFrame!=current){displayedFrame=current;viewImage.setImageBitmap(current);}
            show(viewImage,current!=null);
        }
    }
    final Runnable update=new Runnable(){public void run(){
        Bell b=Bell.live;
        if(b!=null){
            if(shown!=b)active(b);
            refresh(b);
        }else if(screen==2)intro();
        h.postDelayed(this,450);
    }};
    @Override public void onCreate(Bundle state){
        super.onCreate(state);getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setStatusBarColor(BG);getWindow().setNavigationBarColor(BG);
        scroll=new ScrollView(this);scroll.setBackgroundColor(BG);
        page=new LinearLayout(this);page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(d(22),d(28),d(22),d(36));scroll.addView(page);setContentView(scroll);intro();
    }
    @Override protected void onResume(){super.onResume();h.post(update);}
    @Override protected void onPause(){
        h.removeCallbacks(update);
        if(shown!=null&&!shown.room){
            shown.stopPlay();
            shown.media.cancelSpeech();
            shown.media.endWatching("");
            if(viewImage!=null)viewImage.setImageDrawable(null);
            displayedFrame=null;
        }
        super.onPause();
    }
    @Override public void onBackPressed(){if(screen==1||screen==3)intro();else super.onBackPressed();}
}
