package home.moonbell;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Saves direct connections on this device. Media permissions belong to the live session. */
final class PairMemory {
    private static final String ALIAS = "moonbell-direct-pair-v1";
    final String address, pin, mediaCode;

    PairMemory(String address, String pin, String mediaCode) {
        this.address = address;
        this.pin = pin;
        this.mediaCode = mediaCode;
    }

    private static SharedPreferences storage(Context context) {
        return context.getSharedPreferences("direct-pair", Context.MODE_PRIVATE);
    }

    private static String slot(boolean room) { return room ? "room" : "receiver"; }

    static PairMemory read(Context context, boolean room) throws Exception {
        String value = storage(context).getString(slot(room), "");
        if (value.isEmpty()) return null;
        byte[] packet = Base64.decode(value, Base64.NO_WRAP);
        if (packet.length < 28) throw new IOException("Invalid pairing");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, packet, 0, 12));
        cipher.updateAAD(slot(room).getBytes(StandardCharsets.US_ASCII));
        String[] fields = new String(cipher.doFinal(packet, 12, packet.length - 12),
            StandardCharsets.US_ASCII).split("\n", -1);
        if (fields.length != 3 || !fields[1].matches("[0-9]{20}")
            || (room ? !fields[0].isEmpty() || !fields[2].matches("[0-9]{20}")
                : Wire.parse(fields[0]) == null || !fields[2].matches("[0-9]{20}|")))
            throw new IOException("Invalid pairing fields");
        return new PairMemory(fields[0], fields[1], fields[2]);
    }

    void save(Context context, boolean room) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        cipher.updateAAD(slot(room).getBytes(StandardCharsets.US_ASCII));
        byte[] ciphertext = cipher.doFinal((address + "\n" + pin + "\n" + mediaCode)
            .getBytes(StandardCharsets.US_ASCII));
        byte[] iv = cipher.getIV();
        if (iv.length != 12) throw new IOException("Invalid nonce");
        byte[] packet = ByteBuffer.allocate(iv.length + ciphertext.length).put(iv).put(ciphertext).array();
        if (!storage(context).edit().putString(slot(room), Base64.encodeToString(packet, Base64.NO_WRAP)).commit())
            throw new IOException("Could not save pairing");
    }

    static boolean forget(Context context, boolean room) {
        return storage(context).edit().remove(slot(room)).commit();
    }

    private static synchronized SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(ALIAS)) return (SecretKey) store.getKey(ALIAS, null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build());
        return generator.generateKey();
    }
}
