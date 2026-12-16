package home.moonbell;

import android.content.Context;
import android.util.Base64;
import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.*;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

final class PrivateLink {
    static final String SECRET_PATTERN = "[a-f0-9]{64}";
    private static final String STORE_KEY = "moonbell-private-routing-v1";
    final boolean room;
    final String host, id, route, guest;
    volatile String secret;
    final int port;
    final String device;
    private final String localCertificate;
    private volatile String bound;
    volatile String pending = "", connection = "";
    volatile long pairUntil;
    private long pendingUntil;
    private final Context context;
    private final String provision;

    private PrivateLink(Context context, String[] a, boolean room, String secret, String device, String bound) {
        this.context = context.getApplicationContext();
        this.room = room;
        host = a[1];
        port = Integer.parseInt(a[2]);
        id = a[3];
        route = a[4];
        guest = room ? a[5] : route;
        localCertificate = a.length==7 ? a[6] : "";
        this.secret = secret;
        this.device = device;
        this.bound = bound;
        provision = String.join(":", a);
    }

    static String randomKey() {
        byte[] bytes = new byte[32];
        Wire.rng.nextBytes(bytes);
        StringBuilder key = new StringBuilder(64);
        for (byte b : bytes) {
            key.append(Character.forDigit((b & 255) >>> 4, 16));
            key.append(Character.forDigit(b & 15, 16));
        }
        return key.toString();
    }

    static boolean isSecret(String key) { return key.matches(SECRET_PATTERN); }
    static String[] parse(String text, boolean room) throws IOException {
        String[] a = text.trim().split(":", -1);
        boolean local=a.length==7;
        if ((a.length != 6 && !local)
            || !(room ? (local?"mb-host2":"mb-host1") : (local?"mb-join2":"mb-join1")).equals(a[0])
            || !a[1].matches("[a-zA-Z0-9][a-zA-Z0-9.-]{1,251}[a-zA-Z0-9]") || !a[1].contains(".")
            || !a[2].matches("[0-9]{1,5}") || !a[3].matches("[a-f0-9]{32}") || !isSecret(a[4]) || !isSecret(a[5])
            || (local && (Wire.parse(a[1])==null || !Wire.parse(a[1]).isSiteLocalAddress() || !isSecret(a[6]))))
            throw new IOException("Invalid provisioning code");
        int port = Integer.parseInt(a[2]);
        if (port < 1 || port > 65535) throw new IOException("Invalid port");
        return a;
    }

    static PrivateLink importCode(Context context, String text, boolean room) throws Exception {
        String[] a = parse(text, room);
        PrivateLink old = restore(context, room);
        if (old != null && old.provision.equals(String.join(":", a))) return old;
        if (old != null && room) throw new IOException("Remove existing provisioning before replacement");
        PrivateLink link = new PrivateLink(context, a, room, room ? randomKey() : a[5], randomKey(), "");
        link.save();
        return link;
    }

    static PrivateLink restore(Context context, boolean room) throws Exception {
        String value = context.getSharedPreferences("private", Context.MODE_PRIVATE)
            .getString(room ? "room" : "mobile", "");
        if (value.isEmpty()) return null;
        byte[] data = Base64.decode(value, Base64.NO_WRAP);
        if (data.length < 28) throw new IOException("Invalid stored code");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, data, 0, 12));
        String[] saved = new String(cipher.doFinal(data, 12, data.length-12), StandardCharsets.US_ASCII).split("\n",-1);
        if (saved.length != 4 || !isSecret(saved[1]) || !isSecret(saved[2])
            || (!saved[3].isEmpty() && !isSecret(saved[3]))) throw new IOException("Invalid stored key");
        return new PrivateLink(context, parse(saved[0], room), room, saved[1], saved[2], saved[3]);
    }

    private static synchronized SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(STORE_KEY)) return (SecretKey)store.getKey(STORE_KEY, null);
        KeyGenerator keys = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        keys.init(new KeyGenParameterSpec.Builder(STORE_KEY,
            KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build());
        return keys.generateKey();
    }

    private void save() throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] data = cipher.doFinal((provision+"\n"+secret+"\n"+device+"\n"+bound).getBytes(StandardCharsets.US_ASCII));
        byte[] iv = cipher.getIV();
        if (iv.length != 12) throw new IOException("Unexpected nonce size");
        byte[] packet = ByteBuffer.allocate(iv.length+data.length).put(iv).put(data).array();
        if (!context.getSharedPreferences("private", Context.MODE_PRIVATE).edit()
            .putString(room?"room":"mobile",Base64.encodeToString(packet, Base64.NO_WRAP)).commit())
            throw new IOException("Could not save pairing");
    }

    boolean isBound() { return !bound.isEmpty(); }

    static void forget(Context context, boolean room) {
        context.getSharedPreferences("private", Context.MODE_PRIVATE).edit().remove(room?"room":"mobile").commit();
    }

    PrivateLink resetRoom() throws Exception {
        if(!room)throw new IOException("not room");
        PrivateLink fresh = new PrivateLink(context, parse(provision, true), true, randomKey(), device, "");
        fresh.save();
        return fresh;
    }

    synchronized String invite() throws Exception {
        if(isBound())throw new IOException("Already paired");
        secret = randomKey();
        save();
        pending = "";
        pairUntil = Bell.now()+120000;
        return currentInvitation();
    }

    synchronized String currentInvitation(){
        if(isBound()||Bell.now()>=pairUntil)return "";
        boolean local=!localCertificate.isEmpty();
        return (local?"mb-join2:":"mb-join1:")+host+":"+port+":"+id+":"+guest+":"+secret
            +(local?":"+localCertificate:"");
    }

    String fingerprint() { return fingerprint(room ? pending : device); }

    private static String fingerprint(String key) {
        if (key.length()<8) return "";
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.US_ASCII));
            int code = ByteBuffer.wrap(hash).getInt() & 0x7fffffff;
            return String.format(java.util.Locale.ROOT,"%06d",code%1000000);
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    synchronized boolean approve(String candidate) throws Exception {
        if (Bell.now() >= pairUntil || Bell.now() >= pendingUntil || pending.isEmpty() || !pending.equals(candidate) || isBound())
            return false;
        bound = pending;
        try { save(); }
        catch (Exception e) { bound = ""; throw e; }
        pending = "";
        pairUntil = 0;
        return true;
    }

    private synchronized int examine(String identity, String channel) {
        if (isBound()) return MessageDigest.isEqual(bound.getBytes(StandardCharsets.US_ASCII),
            identity.getBytes(StandardCharsets.US_ASCII)) ? 1 : 3;
        if (!"alert".equals(channel) || Bell.now() >= pairUntil) return 3;
        if (pending.isEmpty() || Bell.now() >= pendingUntil || pending.equals(identity)) {
            pending = identity;
            pendingUntil = Bell.now()+12000;
        }
        return 2;
    }

    void authorize(Wire wire, String channel) throws Exception {
        if (room) {
            long[] hello = wire.receive();
            if (hello[0] != 17 || hello[5] != 0) throw new IOException("Invalid device handshake");
            StringBuilder identity = new StringBuilder(64);
            for (int i=1;i<=4;i++) identity.append(String.format(java.util.Locale.ROOT, "%016x",hello[i]));
            int result = examine(identity.toString(), channel);
            wire.send(result,0,0,0,0,0);
            if(result!=1)throw new IOException("Receiver not approved");
        }else{
            long[] hello = new long[6];
            hello[0] = 17;
            for(int i=1;i<=4;i++)hello[i]=Long.parseUnsignedLong(device.substring((i-1)*16,i*16),16);
            wire.send(hello);
            long response=wire.receive()[0];
            if(response!=1){
                if("alert".equals(channel))connection=response==2?"等待卧室端确认同一组验证码":"配对已失效或该手机未获授权";
                throw new IOException("Binding rejected");
            }
        }
    }

    private SSLSocketFactory socketFactory() throws GeneralSecurityException {
        if(localCertificate.isEmpty())return (SSLSocketFactory)SSLSocketFactory.getDefault();
        final byte[] fingerprint=new byte[32];
        for(int i=0;i<fingerprint.length;i++)fingerprint[i]=(byte)Integer.parseInt(localCertificate.substring(i*2,i*2+2),16);
        X509TrustManager pinned=new X509TrustManager(){
            @Override public void checkClientTrusted(X509Certificate[] chain,String authType)throws CertificateException{
                throw new CertificateException("This client only authenticates the configured relay");
            }
            @Override public void checkServerTrusted(X509Certificate[] chain,String authType)throws CertificateException{
                if(chain==null||chain.length==0)throw new CertificateException("Missing relay certificate");
                chain[0].checkValidity();
                try{
                    if(!MessageDigest.isEqual(fingerprint,MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded())))
                        throw new CertificateException("Relay fingerprint does not match");
                }catch(NoSuchAlgorithmException e){throw new CertificateException(e);}
            }
            @Override public X509Certificate[] getAcceptedIssuers(){return new X509Certificate[0];}
        };
        SSLContext context=SSLContext.getInstance("TLS");
        context.init(null,new TrustManager[]{pinned},null);
        return context.getSocketFactory();
    }

    Socket open(String channel, Socket socket) throws IOException, GeneralSecurityException {
        SSLSocketFactory factory=socketFactory();
        socket.connect(new InetSocketAddress(host, port), 5000);
        SSLSocket tls = (SSLSocket)factory.createSocket(socket,host,port,true);
        try {
            tls.setSoTimeout(8000);
            SSLParameters parameters=tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(parameters);
            tls.startHandshake();
            String phase=room?"home":"mobile";
            String header="MB1 "+channel+" "+phase+" "+id+" "+route+"\n";
            tls.getOutputStream().write(header.getBytes(StandardCharsets.US_ASCII));
            tls.getOutputStream().flush();
            tls.setSoTimeout(room?21000:6500);
            StringBuilder reply=new StringBuilder(8);
            for(int i=0;i<8;i++){
                int value=tls.getInputStream().read();
                if(value<0||value==10)break;
                reply.append((char)value);
            }
            if (!reply.toString().equals("OK")){
                if (!room && "alert".equals(channel)) connection="等待卧室端上线";
                throw new IOException("Relay unavailable");
            }
            return tls;
        } catch(IOException | RuntimeException error) {
            try{tls.close();}catch(IOException ignored){}
            throw error;
        }
    }
}
