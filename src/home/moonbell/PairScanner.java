package home.moonbell;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.hardware.Camera;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import com.google.zxing.*;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.google.zxing.qrcode.QRCodeWriter;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A visible rear camera preview used only when the user enters QR pairing. */
public final class PairScanner extends Activity implements SurfaceHolder.Callback {
    static final String INVITATION="invitation";
    private static final int CAMERA_PERMISSION=91;
    private static final String TAG="MoonBellScanner";
    private final Handler main=new Handler();
    private final ExecutorService decode=Executors.newSingleThreadExecutor();
    private Camera camera;
    private SurfaceView preview;
    private SurfaceHolder readySurface;
    private TextView status;
    private boolean resumed,permissionRequested,done;

    static Bitmap render(String code) throws WriterException {
        BitMatrix matrix=new QRCodeWriter().encode(code,BarcodeFormat.QR_CODE,600,600);
        int[] pixels=new int[600*600];
        for(int y=0;y<600;y++)for(int x=0;x<600;x++)
            pixels[y*600+x]=matrix.get(x,y)?0xff000000:0xffffffff;
        return Bitmap.createBitmap(pixels,600,600,Bitmap.Config.ARGB_8888);
    }

    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}

    @Override protected void onCreate(Bundle state){
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE|WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root=new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18),dp(18),dp(18),dp(18));
        status=new TextView(this);
        status.setTextSize(17);
        status.setText("正在启动扫码相机…");
        root.addView(status,new LinearLayout.LayoutParams(-1,dp(72)));
        preview=new SurfaceView(this);
        preview.getHolder().addCallback(this);
        root.addView(preview,new LinearLayout.LayoutParams(-1,0,1f));
        Button retry=new Button(this);
        retry.setText("重试相机");
        retry.setOnClickListener(v->{
            if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED && permissionRequested){
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));
                return;
            }
            release();
            tryPreview();
        });
        root.addView(retry);
        Button cancel=new Button(this);
        cancel.setText("返回");
        cancel.setOnClickListener(v->finish());
        root.addView(cancel);
        setContentView(root);
    }

    @Override protected void onResume(){
        super.onResume();
        resumed=true;
        main.post(this::tryPreview);
    }

    @Override protected void onPause(){
        resumed=false;
        release();
        super.onPause();
    }

    @Override protected void onDestroy(){
        main.removeCallbacksAndMessages(null);
        decode.shutdownNow();
        super.onDestroy();
    }

    @Override public void surfaceCreated(SurfaceHolder surface){
        readySurface=surface;
        tryPreview();
    }
    @Override public void surfaceChanged(SurfaceHolder surface,int format,int width,int height){}
    @Override public void surfaceDestroyed(SurfaceHolder surface){
        readySurface=null;
        release();
    }

    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] results){
        super.onRequestPermissionsResult(request,permissions,results);
        if(request!=CAMERA_PERMISSION)return;
        if(results.length==0||results[0]!=PackageManager.PERMISSION_GRANTED)
            status.setText("月铃尚无相机权限。点「重试相机」进入系统设置。");
        else main.post(this::tryPreview);
    }

    @SuppressWarnings("deprecation")
    private static Camera.Size chooseSize(List<Camera.Size> choices){
        Camera.Size result=null;
        long best=Long.MAX_VALUE;
        if(choices==null)return null;
        for(Camera.Size size:choices){
            long cost=Math.abs((long)size.width*size.height-1280L*720L);
            if(cost<best){result=size;best=cost;}
        }
        return result;
    }

    private void tryPreview(){
        if(!resumed||done||camera!=null||readySurface==null||!readySurface.getSurface().isValid())return;
        if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED){
            if(!permissionRequested){
                permissionRequested=true;
                requestPermissions(new String[]{Manifest.permission.CAMERA},CAMERA_PERMISSION);
            }else status.setText("请在系统设置里允许月铃使用相机。");
            return;
        }
        try{
            int rear=-1;
            Camera.CameraInfo info=new Camera.CameraInfo();
            for(int i=0;i<Camera.getNumberOfCameras();i++){
                Camera.getCameraInfo(i,info);
                if(info.facing==Camera.CameraInfo.CAMERA_FACING_BACK){rear=i;break;}
            }
            if(rear<0)throw new IllegalStateException("No rear camera");
            camera=Camera.open(rear);
            Camera.Parameters parameters=camera.getParameters();
            Camera.Size target=chooseSize(parameters.getSupportedPreviewSizes());
            if(target!=null)parameters.setPreviewSize(target.width,target.height);
            List<Integer> formats=parameters.getSupportedPreviewFormats();
            if(formats!=null&&formats.contains(ImageFormat.NV21))parameters.setPreviewFormat(ImageFormat.NV21);
            List<String> focus=parameters.getSupportedFocusModes();
            if(focus!=null&&focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))
                parameters.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            try{camera.setParameters(parameters);}
            catch(RuntimeException unsupported){android.util.Log.w(TAG,"Phone rejected optional preview settings");}
            int degrees=getWindowManager().getDefaultDisplay().getRotation()*90;
            camera.setDisplayOrientation((info.orientation-degrees+360)%360);
            camera.setPreviewDisplay(readySurface);
            camera.startPreview();
            Camera.Parameters current=camera.getParameters();
            Camera.Size size=current.getPreviewSize();
            status.setText("把卧室端二维码放进画面，距离约 20–40 厘米。");
            Camera active=camera;
            camera.setErrorCallback((error,who)->{
                if(camera==who)fail("系统相机报错，可关闭其他相机应用后重试。",null);
            });
            camera.setOneShotPreviewCallback((bytes,source)->scan(active,bytes,size.width,size.height));
            try{if(focus!=null&&focus.contains(Camera.Parameters.FOCUS_MODE_AUTO)
                &&!Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE.equals(current.getFocusMode()))
                camera.autoFocus((success,who)->{});
            }catch(RuntimeException ignored){}
        }catch(Exception error){fail("相机无法打开。请检查权限，或关闭其他正在使用相机的应用。",error);}
    }

    private void scan(Camera active,byte[] bytes,int width,int height){
        if(done||active!=camera||!resumed)return;
        if(bytes==null||bytes.length<(long)width*height){nextFrame(active,width,height);return;}
        decode.execute(()->{
            String found=null;
            try{
                PlanarYUVLuminanceSource source=new PlanarYUVLuminanceSource(bytes,width,height,0,0,width,height,false);
                BinaryBitmap image=new BinaryBitmap(new HybridBinarizer(source));
                String code=new QRCodeReader().decode(image,java.util.Collections.singletonMap(DecodeHintType.TRY_HARDER,true)).getText();
                PrivateLink.parse(code,false);
                found=code;
            }catch(Exception ignored){}
            String result=found;
            main.post(()->{
                if(done||!resumed||active!=camera)return;
                if(result==null){nextFrame(active,width,height);return;}
                done=true;
                setResult(RESULT_OK,new Intent().putExtra(INVITATION,result));
                finish();
            });
        });
    }

    private void nextFrame(Camera active,int width,int height){
        main.postDelayed(()->{
            if(!resumed||done||camera!=active)return;
            try{active.setOneShotPreviewCallback((bytes,source)->scan(active,bytes,width,height));}
            catch(RuntimeException error){fail("取不到相机画面，请重试。",error);}
        },120);
    }

    private void fail(String message,Exception error){
        if(error==null)android.util.Log.w(TAG,message);else android.util.Log.w(TAG,message,error);
        release();
        status.setText(message);
    }

    private void release(){
        Camera active=camera;
        camera=null;
        if(active==null)return;
        try{
            active.setOneShotPreviewCallback(null);
            active.setErrorCallback(null);
            active.stopPreview();
        }catch(RuntimeException ignored){}
        try{active.release();}catch(RuntimeException ignored){}
    }
}
