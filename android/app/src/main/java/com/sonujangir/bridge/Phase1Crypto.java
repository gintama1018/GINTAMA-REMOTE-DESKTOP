package com.sonujangir.bridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import com.goterl.lazysodium.LazySodiumAndroid;
import com.goterl.lazysodium.SodiumAndroid;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Locale;
import java.util.TreeMap;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Phase 1 & 2 Cryptographic Core for Android Phone Client.
 *
 * Implements:
 *  - bridge_relay_auth_v1     (EC P-256 Relay challenge-response)
 *  - bridge_decision_sign_v1  (per-use hardware BiometricPrompt.CryptoObject EC P-256)
 *  - bridge_e2e_wrap_v1       (AES-256-GCM hardware wrapper for X25519 private key & AEAD session keys)
 *  - X25519 + HKDF-SHA-256 + XChaCha20-Poly1305 AEAD (exact parity with desktop/crypto_core.js)
 */
public final class Phase1Crypto {

    private static final String TAG = "Phase1Crypto";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String PREFS_NAME = "bridge_prefs";
    private static final String PREF_E2E_PUB = "e2e_x25519_pub_b64";
    private static final String PREF_E2E_PRIV_WRAP = "e2e_x25519_priv_wrap";
    private static final String PREF_KD2P_WRAP = "e2e_kd2p_wrap";
    private static final String PREF_KP2D_WRAP = "e2e_kp2d_wrap";

    public static final String AUTH_ALIAS = "bridge_relay_auth_v1";
    public static final String DECISION_ALIAS = "bridge_decision_sign_v1";
    public static final String E2E_WRAP_ALIAS = "bridge_e2e_wrap_v1";

    private static volatile LazySodiumAndroid sodiumInstance;

    private Phase1Crypto() {}

    public static LazySodiumAndroid sodium() {
        if (sodiumInstance == null) {
            synchronized (Phase1Crypto.class) {
                if (sodiumInstance == null) {
                    sodiumInstance = new LazySodiumAndroid(new SodiumAndroid());
                }
            }
        }
        return sodiumInstance;
    }

    public static synchronized void ensureAuthKeyPair() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        if (ks.containsAlias(AUTH_ALIAS)) return;

        KeyPairGenerator kpg = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE);
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                AUTH_ALIAS,
                KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(false)
                .build();
        kpg.initialize(spec);
        kpg.generateKeyPair();
        Log.i(TAG, "Generated Relay auth EC P-256 KeyStore keypair");
    }

    public static synchronized void ensureDecisionKeyPair() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        if (ks.containsAlias(DECISION_ALIAS)) return;

        KeyPairGenerator kpg = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE);
        KeyGenParameterSpec.Builder builder = new KeyGenParameterSpec.Builder(
                DECISION_ALIAS,
                KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(true)
                .setInvalidatedByBiometricEnrollment(true);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG);
        } else {
            builder.setUserAuthenticationValidityDurationSeconds(-1);
        }

        kpg.initialize(builder.build());
        kpg.generateKeyPair();
        Log.i(TAG, "Generated hardware-gated Biometric EC P-256 decision keypair");
    }

    public static synchronized void resetDecisionKeyPair() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        if (ks.containsAlias(DECISION_ALIAS)) {
            ks.deleteEntry(DECISION_ALIAS);
        }
        ensureDecisionKeyPair();
    }

    private static synchronized SecretKey ensureWrapKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        if (!ks.containsAlias(E2E_WRAP_ALIAS)) {
            KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
            KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                    E2E_WRAP_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build();
            kg.init(spec);
            kg.generateKey();
        }
        return (SecretKey) ks.getKey(E2E_WRAP_ALIAS, null);
    }

    private static String wrapSecret(byte[] plainBytes) throws Exception {
        SecretKey k = ensureWrapKey();
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, k);
        byte[] iv = c.getIV(); // 12 bytes
        byte[] ct = c.doFinal(plainBytes);
        byte[] combined = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, combined, 0, iv.length);
        System.arraycopy(ct, 0, combined, iv.length, ct.length);
        return Base64.encodeToString(combined, Base64.NO_WRAP);
    }

    private static byte[] unwrapSecret(String wrappedB64) throws Exception {
        if (wrappedB64 == null || wrappedB64.isEmpty()) return null;
        byte[] combined = Base64.decode(wrappedB64, Base64.NO_WRAP);
        if (combined.length < 13) return null;
        byte[] iv = Arrays.copyOfRange(combined, 0, 12);
        byte[] ct = Arrays.copyOfRange(combined, 12, combined.length);
        SecretKey k = ensureWrapKey();
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(128, iv));
        return c.doFinal(ct);
    }

    public static synchronized String getOrCreateE2ePublicKeyB64(Context context) throws Exception {
        SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String existingPub = prefs.getString(PREF_E2E_PUB, "");
        String existingPriv = prefs.getString(PREF_E2E_PRIV_WRAP, "");
        if (!existingPub.isEmpty() && !existingPriv.isEmpty()) {
            return existingPub;
        }
        byte[] priv = new byte[32];
        new SecureRandom().nextBytes(priv);
        byte[] pub = new byte[32];
        if (!sodium().cryptoScalarMultBase(pub, priv)) {
            throw new IllegalStateException("cryptoScalarMultBase failed");
        }
        String pubB64 = Base64.encodeToString(pub, Base64.NO_WRAP);
        prefs.edit()
                .putString(PREF_E2E_PUB, pubB64)
                .putString(PREF_E2E_PRIV_WRAP, wrapSecret(priv))
                .apply();
        Arrays.fill(priv, (byte) 0);
        return pubB64;
    }

    public static synchronized void deriveAndStoreE2eeSessionKeys(
            Context context,
            String desktopE2ePubB64,
            String pskHex,
            String ticket,
            String desktopId,
            String phoneId) throws Exception {
        SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        getOrCreateE2ePublicKeyB64(context);
        byte[] myPriv = unwrapSecret(prefs.getString(PREF_E2E_PRIV_WRAP, ""));
        if (myPriv == null || myPriv.length != 32) {
            throw new IllegalStateException("X25519 private key unavailable");
        }
        byte[] peerPub = Base64.decode(desktopE2ePubB64.trim(), Base64.NO_WRAP);
        if (peerPub.length != 32) {
            throw new IllegalArgumentException("Invalid peer X25519 public key length");
        }
        byte[] shared = new byte[32];
        boolean ok = sodium().cryptoScalarMult(shared, myPriv, peerPub);
        Arrays.fill(myPriv, (byte) 0);
        if (!ok) {
            throw new GeneralSecurityException("X25519 key agreement rejected low-order point");
        }

        byte[] pskBytes = hexDecode(pskHex);
        byte[] ikm = new byte[shared.length + pskBytes.length];
        System.arraycopy(shared, 0, ikm, 0, shared.length);
        System.arraycopy(pskBytes, 0, ikm, shared.length, pskBytes.length);
        Arrays.fill(shared, (byte) 0);
        Arrays.fill(pskBytes, (byte) 0);

        byte[] salt = (ticket + "|" + desktopId + "|" + phoneId).getBytes(StandardCharsets.UTF_8);
        byte[] kD2p = hkdfSha256(ikm, salt, "BR2 AEAD d2p v1".getBytes(StandardCharsets.UTF_8), 32);
        byte[] kP2d = hkdfSha256(ikm, salt, "BR2 AEAD p2d v1".getBytes(StandardCharsets.UTF_8), 32);
        Arrays.fill(ikm, (byte) 0);

        prefs.edit()
                .putString(PREF_KD2P_WRAP, wrapSecret(kD2p))
                .putString(PREF_KP2D_WRAP, wrapSecret(kP2d))
                .apply();
        Arrays.fill(kD2p, (byte) 0);
        Arrays.fill(kP2d, (byte) 0);
        Log.i(TAG, "Derived & hardware-wrapped X25519 AEAD session keys (BR2)");
    }

    public static synchronized void clearE2eeSessionKeys(Context context) {
        context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(PREF_KD2P_WRAP)
                .remove(PREF_KP2D_WRAP)
                .apply();
    }

    public static boolean hasE2eeSessionKeys(Context context) {
        SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return !prefs.getString(PREF_KD2P_WRAP, "").isEmpty()
                && !prefs.getString(PREF_KP2D_WRAP, "").isEmpty();
    }

    public static byte[] loadInboundD2pKey(Context context) throws Exception {
        SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return unwrapSecret(prefs.getString(PREF_KD2P_WRAP, ""));
    }

    public static byte[] loadOutboundP2dKey(Context context) throws Exception {
        SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return unwrapSecret(prefs.getString(PREF_KP2D_WRAP, ""));
    }

    public static JSONObject encryptEnvelopePayload(
            int v,
            String from,
            String to,
            long seq,
            String msgClass,
            JSONObject payloadObj,
            byte[] key32) throws Exception {
        if (key32 == null || key32.length != 32) {
            throw new GeneralSecurityException("Missing 32-byte E2EE key");
        }
        byte[] nonce = new byte[24];
        new SecureRandom().nextBytes(nonce);
        byte[] pt = payloadObj.toString().getBytes(StandardCharsets.UTF_8);
        byte[] aad = ("BR2|" + v + "|" + from + "|" + to + "|" + seq + "|" + msgClass).getBytes(StandardCharsets.UTF_8);
        byte[] ct = new byte[pt.length + 16];
        long[] ctLen = new long[1];

        boolean ok = sodium().cryptoAeadXChaCha20Poly1305IetfEncrypt(
                ct, ctLen, pt, pt.length, aad, aad.length, null, nonce, key32);
        if (!ok) {
            throw new GeneralSecurityException("AEAD encryption failed");
        }
        byte[] trimmed = (ctLen[0] == ct.length) ? ct : Arrays.copyOf(ct, (int) ctLen[0]);

        JSONObject enc = new JSONObject();
        enc.put("alg", "xchacha20-poly1305");
        enc.put("n", Base64.encodeToString(nonce, Base64.NO_WRAP));
        enc.put("ct", Base64.encodeToString(trimmed, Base64.NO_WRAP));
        return enc;
    }

    public static JSONObject decryptEnvelopePayload(
            int v,
            String from,
            String to,
            long seq,
            String msgClass,
            JSONObject encObj,
            byte[] key32) throws Exception {
        if (key32 == null || key32.length != 32) {
            throw new GeneralSecurityException("Missing 32-byte E2EE key");
        }
        if (encObj == null || !"xchacha20-poly1305".equals(encObj.optString("alg", ""))) {
            throw new GeneralSecurityException("Unsupported AEAD algorithm");
        }
        byte[] nonce = Base64.decode(encObj.optString("n", ""), Base64.NO_WRAP);
        byte[] ct = Base64.decode(encObj.optString("ct", ""), Base64.NO_WRAP);
        if (nonce.length != 24 || ct.length < 16) {
            throw new GeneralSecurityException("Invalid AEAD nonce or ciphertext length");
        }
        byte[] aad = ("BR2|" + v + "|" + from + "|" + to + "|" + seq + "|" + msgClass).getBytes(StandardCharsets.UTF_8);
        byte[] pt = new byte[ct.length - 16];
        long[] ptLen = new long[1];

        boolean ok = sodium().cryptoAeadXChaCha20Poly1305IetfDecrypt(
                pt, ptLen, null, ct, ct.length, aad, aad.length, nonce, key32);
        if (!ok) {
            throw new GeneralSecurityException("AEAD authentication tag mismatch");
        }
        return new JSONObject(new String(pt, 0, (int) ptLen[0], StandardCharsets.UTF_8));
    }

    public static byte[] decryptStreamBytes(
            byte[] encBytes,
            String from,
            String to,
            long seq,
            int streamTypeByte,
            byte[] key32) throws Exception {
        if (key32 == null || key32.length != 32 || encBytes == null || encBytes.length < 24 + 16) {
            throw new GeneralSecurityException("Invalid encrypted BRMS stream frame");
        }
        byte[] nonce = Arrays.copyOfRange(encBytes, 0, 24);
        byte[] ct = Arrays.copyOfRange(encBytes, 24, encBytes.length);
        byte[] aad = ("BRMS|" + from + "|" + to + "|" + seq + "|" + streamTypeByte).getBytes(StandardCharsets.UTF_8);
        byte[] pt = new byte[ct.length - 16];
        long[] ptLen = new long[1];

        boolean ok = sodium().cryptoAeadXChaCha20Poly1305IetfDecrypt(
                pt, ptLen, null, ct, ct.length, aad, aad.length, nonce, key32);
        if (!ok) {
            throw new GeneralSecurityException("BRMS stream AEAD verification failed");
        }
        return (ptLen[0] == pt.length) ? pt : Arrays.copyOf(pt, (int) ptLen[0]);
    }

    public static String getAuthPublicKeyPem() throws Exception {
        ensureAuthKeyPair();
        return getPublicKeyPem(AUTH_ALIAS);
    }

    public static String getDecisionPublicKeyPem() throws Exception {
        ensureDecisionKeyPair();
        return getPublicKeyPem(DECISION_ALIAS);
    }

    private static String getPublicKeyPem(String alias) throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        Certificate cert = ks.getCertificate(alias);
        if (cert == null) throw new IllegalStateException("Missing KeyStore certificate for " + alias);
        byte[] der = cert.getPublicKey().getEncoded();
        return derToPem(der);
    }

    public static String derToPem(byte[] spkiDer) {
        String b64 = Base64.encodeToString(spkiDer, Base64.NO_WRAP);
        StringBuilder sb = new StringBuilder("-----BEGIN PUBLIC KEY-----\n");
        for (int i = 0; i < b64.length(); i += 64) {
            int end = Math.min(i + 64, b64.length());
            sb.append(b64, i, end).append('\n');
        }
        sb.append("-----END PUBLIC KEY-----");
        return sb.toString();
    }

    public static byte[] pemToDer(String pem) {
        if (pem == null) return new byte[0];
        String clean = pem
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s+", "");
        return Base64.decode(clean, Base64.DEFAULT);
    }

    public static String keyFingerprintHex(String pubPem) throws Exception {
        byte[] der = pemToDer(pubPem);
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        byte[] digest = sha.digest(der);
        return hexEncode(digest).substring(0, 32);
    }

    public static String signRelayAuthChallenge(String nonce, String deviceId, String role) throws Exception {
        ensureAuthKeyPair();
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        PrivateKey privKey = (PrivateKey) ks.getKey(AUTH_ALIAS, null);
        if (privKey == null) throw new IllegalStateException("Auth private key missing");

        String message = "BR1_AUTH|" + nonce + "|" + deviceId + "|" + role + "|1";
        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(privKey);
        sig.update(message.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(sig.sign(), Base64.NO_WRAP);
    }

    public static Signature initDecisionSignature() throws Exception {
        ensureDecisionKeyPair();
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        PrivateKey privKey = (PrivateKey) ks.getKey(DECISION_ALIAS, null);
        if (privKey == null) throw new IllegalStateException("Decision private key missing");

        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(privKey);
        return sig;
    }

    public static String signDecisionPayload(
            Signature authenticatedSig,
            String rid,
            String digest,
            String decision,
            long expMs,
            String phoneDeviceId) throws Exception {
        String message = "BR1_DEC|" + rid + "|" + digest + "|" + decision + "|" + expMs + "|" + phoneDeviceId;
        authenticatedSig.update(message.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(authenticatedSig.sign(), Base64.NO_WRAP);
    }

    public static String escapeJsonString(String str) {
        if (str == null) return "\"\"";
        StringBuilder out = new StringBuilder(str.length() + 4);
        out.append('"');
        for (int i = 0; i < str.length(); i++) {
            char ch = str.charAt(i);
            if (ch == '"') out.append("\\\"");
            else if (ch == '\\') out.append("\\\\");
            else if (ch == '\b') out.append("\\b");
            else if (ch == '\f') out.append("\\f");
            else if (ch == '\n') out.append("\\n");
            else if (ch == '\r') out.append("\\r");
            else if (ch == '\t') out.append("\\t");
            else if (ch < 0x20) out.append(String.format(Locale.US, "\\u%04x", (int) ch));
            else out.append(ch);
        }
        out.append('"');
        return out.toString();
    }

    public static String canonicalJson(Object val) throws JSONException {
        if (val == null || val == JSONObject.NULL) return "null";
        if (val instanceof Boolean) return ((Boolean) val) ? "true" : "false";
        if (val instanceof Number) {
            double d = ((Number) val).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return "null";
            if ((val instanceof Double || val instanceof Float)
                    && d == Math.rint(d)
                    && d >= Long.MIN_VALUE
                    && d <= Long.MAX_VALUE) {
                return Long.toString((long) d);
            }
            return val.toString();
        }
        if (val instanceof String) return escapeJsonString((String) val);
        if (val instanceof JSONArray) {
            JSONArray arr = (JSONArray) val;
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < arr.length(); i++) {
                if (i > 0) sb.append(',');
                sb.append(canonicalJson(arr.get(i)));
            }
            sb.append(']');
            return sb.toString();
        }
        if (val instanceof JSONObject) {
            JSONObject obj = (JSONObject) val;
            TreeMap<String, Object> sorted = new TreeMap<>();
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                sorted.put(k, obj.get(k));
            }
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (String k : sorted.keySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(escapeJsonString(k)).append(':').append(canonicalJson(sorted.get(k)));
            }
            sb.append('}');
            return sb.toString();
        }
        return escapeJsonString(String.valueOf(val));
    }

    public static String computeDecisionDigest(
            String tool,
            JSONObject args,
            String cwd,
            String workspace,
            String rid) throws Exception {
        JSONObject root = new JSONObject();
        root.put("args", args != null ? args : new JSONObject());
        root.put("cwd", cwd != null ? cwd : "");
        root.put("rid", rid != null ? rid : "");
        root.put("tool", tool != null ? tool : "");
        root.put("workspace", workspace != null ? workspace : "");

        String canon = canonicalJson(root);
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        return hexEncode(sha.digest(canon.getBytes(StandardCharsets.UTF_8)));
    }

    public static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int outLen) throws Exception {
        Mac hmac = Mac.getInstance("HmacSHA256");
        hmac.init(new SecretKeySpec(salt != null && salt.length > 0 ? salt : new byte[32], "HmacSHA256"));
        byte[] prk = hmac.doFinal(ikm);

        byte[] result = new byte[outLen];
        byte[] prev = new byte[0];
        int offset = 0;
        byte counter = 1;
        while (offset < outLen) {
            Mac expand = Mac.getInstance("HmacSHA256");
            expand.init(new SecretKeySpec(prk, "HmacSHA256"));
            expand.update(prev);
            if (info != null) expand.update(info);
            expand.update(counter++);
            prev = expand.doFinal();
            int copy = Math.min(prev.length, outLen - offset);
            System.arraycopy(prev, 0, result, offset, copy);
            offset += copy;
        }
        return result;
    }

    public static String derivePairingSas(
            String pskHex,
            String desktopPubPem,
            String phoneAuthPubPem,
            String ticket) throws Exception {
        String saltStr = keyFingerprintHex(desktopPubPem)
                + ":" + keyFingerprintHex(phoneAuthPubPem)
                + ":" + ticket;
        byte[] ikm = hexDecode(pskHex);
        byte[] salt = saltStr.getBytes(StandardCharsets.UTF_8);
        byte[] info = "BR1 SAS v1".getBytes(StandardCharsets.UTF_8);
        byte[] t1 = hkdfSha256(ikm, salt, info, 4);

        long num = ((t1[0] & 0xFFL) << 24)
                | ((t1[1] & 0xFFL) << 16)
                | ((t1[2] & 0xFFL) << 8)
                | (t1[3] & 0xFFL);
        return String.format(Locale.US, "%06d", num % 1000000L);
    }

    public static String hexEncode(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }

    public static byte[] hexDecode(String hex) {
        if (hex == null) return new byte[0];
        String clean = hex.trim();
        int len = clean.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len - 1; i += 2) {
            out[i / 2] = (byte) ((Character.digit(clean.charAt(i), 16) << 4)
                    + Character.digit(clean.charAt(i + 1), 16));
        }
        return out;
    }
}
