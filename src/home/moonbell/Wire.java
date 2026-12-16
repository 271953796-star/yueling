package home.moonbell;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import javax.crypto.*;
import javax.crypto.spec.*;
import java.util.*;

// Fixed-width authenticated status packets. One optional, explicitly requested clip.
final class Wire {
    static final int PORT=42367;
    static final SecureRandom rng=new SecureRandom();
    static String code(){
        StringBuilder b=new StringBuilder();
        for(int i=0;i<20;i++) b.append(rng.nextInt(10));
        return b.toString();
    }
    static InetAddress parse(String ip){
        try {
            String[] parts=ip.split("\\.",-1);
            if(parts.length!=4) return null;
            byte[] buf=new byte[4];
            for(int i=0;i<4;i++){
                if(!parts[i].matches("0|[1-9][0-9]{0,2}")) return null;
                int n=Integer.parseInt(parts[i]); if(n>255)return null;
                buf[i]=(byte)n;
            }
            InetAddress a=InetAddress.getByAddress(buf);
            return allowed(a)?a:null;
        }catch(Exception ex){return null;}
    }
    static boolean mesh(InetAddress a){
        byte[] b=a.getAddress();
        return b.length==4 && b[0]==100 && (b[1]&0xc0)==64;
    }
    static boolean allowed(InetAddress a){
        return a instanceof Inet4Address && (a.isSiteLocalAddress() || mesh(a));
    }
    static String addresses(){
        StringBuilder text=new StringBuilder();
        try{
            for(NetworkInterface n:Collections.list(NetworkInterface.getNetworkInterfaces())){
                if(!n.isUp()||n.isLoopback()) continue;
                for(InetAddress a:Collections.list(n.getInetAddresses())){
                    if(allowed(a)) text.append(mesh(a)?"100 段   ":"内网      ").append(a.getHostAddress()).append("\n");
                }
            }
        }catch(Exception ignored){}
        return text.length()==0?"未找到内网地址":text.toString().trim();
    }

    private final DataInputStream in;
    private final DataOutputStream out;
    private final SecretKeySpec key;
    private final boolean room;
    private long written, read;

    Wire(Socket socket, String pin, boolean room) throws Exception{
        this(socket, pin, room, "moonbell:1");
    }
    Wire(Socket socket, String pin, boolean room, String protocol) throws Exception{
        if(!pin.matches("[0-9]{20}|[a-f0-9]{64}")) throw new IOException("code");
        this.room=room;
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(5500);
        in=new DataInputStream(socket.getInputStream());
        out=new DataOutputStream(socket.getOutputStream());
        byte[] ours=new byte[32], theirs=new byte[32]; rng.nextBytes(ours);
        out.write(ours);out.flush();in.readFully(theirs);
        byte[] agreed=null, ourPublic=null, theirPublic=null;
        if(protocol.startsWith("moonbell:private:")){
            KeyPairGenerator generator=KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"),rng);
            KeyPair ephemeral=generator.generateKeyPair();
            ourPublic=ephemeral.getPublic().getEncoded();
            out.writeShort(ourPublic.length);
            out.write(ourPublic);
            out.flush();
            int length=in.readUnsignedShort();
            if(length<80||length>128)throw new IOException("Invalid ephemeral key");
            theirPublic=new byte[length];
            in.readFully(theirPublic);
            PublicKey received=KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(theirPublic));
            KeyAgreement agreement=KeyAgreement.getInstance("ECDH");
            agreement.init(ephemeral.getPrivate());
            agreement.doPhase(received,true);
            agreed=agreement.generateSecret();
        }
        Mac m=Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(pin.getBytes(StandardCharsets.US_ASCII),"HmacSHA256"));
        m.update(protocol.getBytes(StandardCharsets.US_ASCII));
        m.update(room?ours:theirs);m.update(room?theirs:ours);
        if(agreed!=null){
            byte[] roomPublic=room?ourPublic:theirPublic, mobilePublic=room?theirPublic:ourPublic;
            m.update((byte)roomPublic.length);
            m.update(roomPublic);
            m.update((byte)mobilePublic.length);
            m.update(mobilePublic);
            m.update(agreed);
            Arrays.fill(agreed,(byte)0);
        }
        key=new SecretKeySpec(m.doFinal(),"AES");
    }
    private Cipher cipher(int mode,boolean direction,long seq)throws Exception{
        Cipher c=Cipher.getInstance("AES/GCM/NoPadding");
        byte[] iv=ByteBuffer.allocate(12).putInt(direction?1:0).putLong(seq).array();
        c.init(mode,key,new GCMParameterSpec(128,iv)); return c;
    }
    void send(long... fields)throws Exception{
        if(fields.length!=6)throw new IOException("fields");
        ByteBuffer b=ByteBuffer.allocate(48);
        for(long n:fields)b.putLong(n);
        out.write(cipher(Cipher.ENCRYPT_MODE,room,written++).doFinal(b.array()));out.flush();
    }
    long[] receive()throws Exception{
        byte[] buf=new byte[64];in.readFully(buf);
        ByteBuffer b=ByteBuffer.wrap(cipher(Cipher.DECRYPT_MODE,!room,read++).doFinal(buf));
        long[] a=new long[6];for(int i=0;i<6;i++)a[i]=b.getLong();return a;
    }
    void sendClip(byte[] data)throws Exception{
        if(!room||data.length!=Clips.TOTAL*2)throw new IOException();
        try { out.write(cipher(Cipher.ENCRYPT_MODE,true,written++).doFinal(data));out.flush(); }
        finally {Arrays.fill(data,(byte)0);}
    }
    byte[] readClip()throws Exception{
        if(room)throw new IOException();
        byte[] buf=new byte[Clips.TOTAL*2+16];in.readFully(buf);
        return cipher(Cipher.DECRYPT_MODE,true,read++).doFinal(buf);
    }
    void sendPayload(byte[] data,int maximum)throws Exception{
        if(data.length<=0||data.length>maximum)throw new IOException("payload size");
        out.write(cipher(Cipher.ENCRYPT_MODE,room,written++).doFinal(data));
        out.flush();
    }
    byte[] readPayload(int size,int maximum)throws Exception{
        if(size<=0||size>maximum)throw new IOException("payload size");
        byte[] encrypted=new byte[size+16];
        in.readFully(encrypted);
        return cipher(Cipher.DECRYPT_MODE,!room,read++).doFinal(encrypted);
    }
}
