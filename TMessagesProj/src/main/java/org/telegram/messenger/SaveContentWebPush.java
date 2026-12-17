package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * SaveContent: notifications while the app is closed.
 *
 * Telegram's own FCM cannot reach us (it is Telegram's Firebase project), so
 * each account registers a Web Push subscription (token_type 10) whose
 * endpoint is our server: https://telesave.sbs/api/app/push/{id}. Telegram
 * posts each push there encrypted to a key that only this phone has (the
 * "aesgcm" Web Push encryption); our server forwards the still-encrypted body
 * through our own Firebase project (TeleSave) as a data message, and this
 * class decrypts it and hands the JSON to Telegram's normal push handling.
 *
 * Per account (by user id) the prefs file "sc_webpush" keeps: the random
 * subscription id, the P-256 key pair and the 16-byte auth secret.
 */
public class SaveContentWebPush {

    public static final boolean ENABLED = true;
    private static final String PREFS = "sc_webpush";
    private static final String URL_REGISTER = "https://telesave.sbs/api/app/push_register";

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String b64u(byte[] b) {
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static byte[] unb64u(String s) {
        return Base64.decode(s, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    /** The account's subscription: id, keys, auth. Created once, then kept. */
    private static synchronized String[] subscription(long uid) throws Exception {
        SharedPreferences p = prefs();
        String id = p.getString("id_" + uid, null);
        if (id != null) {
            return new String[]{id, p.getString("priv_" + uid, ""), p.getString("pub_" + uid, ""), p.getString("auth_" + uid, "")};
        }
        SecureRandom rnd = new SecureRandom();
        byte[] idBytes = new byte[24];
        rnd.nextBytes(idBytes);
        id = b64u(idBytes);
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"), rnd);
        KeyPair kp = g.generateKeyPair();
        byte[] auth = new byte[16];
        rnd.nextBytes(auth);
        String priv = b64u(kp.getPrivate().getEncoded());
        String pub = b64u(kp.getPublic().getEncoded());
        p.edit().putString("id_" + uid, id).putString("priv_" + uid, priv).putString("pub_" + uid, pub)
                .putString("auth_" + uid, b64u(auth)).commit();
        return new String[]{id, priv, pub, b64u(auth)};
    }

    private static byte[] uncompressed(ECPublicKey k) {
        byte[] out = new byte[65];
        out[0] = 4;
        copy32(k.getW().getAffineX(), out, 1);
        copy32(k.getW().getAffineY(), out, 33);
        return out;
    }

    private static void copy32(BigInteger v, byte[] out, int off) {
        byte[] b = v.toByteArray();
        int n = Math.min(b.length, 32);
        System.arraycopy(b, b.length - n, out, off + 32 - n, n);
    }

    /**
     * MessagesController.registerForPush for FCM: tell our server id → this
     * phone's FCM token, then register our endpoint with Telegram (Web Push).
     */
    public static void register(int account, String fcmToken, Runnable done) {
        Utilities.globalQueue.postRunnable(() -> {
            try {
                long uid = UserConfig.getInstance(account).getClientUserId();
                if (uid == 0) {
                    AndroidUtilities.runOnUIThread(done);
                    return;
                }
                String[] sub = subscription(uid);
                JSONObject body = new JSONObject().put("id", sub[0]).put("fcm", fcmToken);
                JSONObject res = new JSONObject(post(URL_REGISTER, body.toString()));
                String endpoint = res.optString("endpoint");
                if (!res.optBoolean("ok") || endpoint.isEmpty()) {
                    FileLog.d("SaveContent push: our server did not take the subscription");
                    AndroidUtilities.runOnUIThread(done);
                    return;
                }
                KeyFactory kf = KeyFactory.getInstance("EC");
                ECPublicKey pub = (ECPublicKey) kf.generatePublic(new X509EncodedKeySpec(unb64u(sub[2])));
                JSONObject token = new JSONObject().put("endpoint", endpoint)
                        .put("keys", new JSONObject().put("p256dh", b64u(uncompressed(pub))).put("auth", sub[3]));
                AndroidUtilities.runOnUIThread(() -> {
                    if (SharedConfig.pushAuthKey == null) {
                        SharedConfig.pushAuthKey = new byte[256];
                        Utilities.random.nextBytes(SharedConfig.pushAuthKey);
                        SharedConfig.saveConfig();
                    }
                    TL_account.registerDevice req = new TL_account.registerDevice();
                    req.token_type = 10;
                    req.token = token.toString();
                    req.no_muted = false;
                    req.secret = SharedConfig.pushAuthKey;
                    ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                        if (response instanceof TLRPC.TL_boolTrue) {
                            UserConfig.getInstance(account).registeredForPush = true;
                            SharedConfig.pushString = fcmToken;
                            SharedConfig.pushType = PushListenerController.PUSH_TYPE_FIREBASE;
                            UserConfig.getInstance(account).saveConfig(false);
                            FileLog.d("SaveContent push: account " + account + " registered (web push via TeleSave)");
                        } else {
                            FileLog.d("SaveContent push: Telegram refused the web push registration: " + (error != null ? error.text : "?"));
                        }
                        done.run();
                    }));
                });
            } catch (Throwable e) {
                FileLog.e(e);
                AndroidUtilities.runOnUIThread(done);
            }
        });
    }

    /** GcmPushListenerService: true when this was one of ours (handled here). */
    public static boolean onMessage(Map<String, String> data, long time) {
        String id = data.get("wp");
        if (id == null) {
            return false;
        }
        try {
            long uid = 0;
            SharedPreferences p = prefs();
            for (Map.Entry<String, ?> e : p.getAll().entrySet()) {
                if (e.getKey().startsWith("id_") && id.equals(e.getValue())) {
                    uid = Long.parseLong(e.getKey().substring(3));
                    break;
                }
            }
            if (uid == 0) {
                FileLog.d("SaveContent push: unknown subscription");
                return true;
            }
            byte[] plain = decryptAesgcm(Base64.decode(data.get("p"), Base64.DEFAULT), data.get("ck"), data.get("en"),
                    unb64u(p.getString("priv_" + uid, "")), unb64u(p.getString("pub_" + uid, "")), unb64u(p.getString("auth_" + uid, "")));
            JSONObject json = new JSONObject(new String(plain, StandardCharsets.UTF_8));
            if (json.has("p")) {
                // Telegram's usual push body inside (measured 2026-12-17): {"p": <MTProto-encrypted
                // with the registerDevice secret>} — exactly what its own FCM carries
                PushListenerController.processRemoteMessage(PushListenerController.PUSH_TYPE_FIREBASE, json.getString("p"), time);
                return true;
            }
            if (!json.has("user_id")) {
                json.put("user_id", String.valueOf(uid));
            }
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("SaveContent push: decrypted, keys " + json.names());
            }
            PushListenerController.processRemoteMessage(PushListenerController.PUSH_TYPE_FIREBASE, json.toString(), time);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return true;
    }

    private static String param(String header, String name) {
        if (header == null) {
            return null;
        }
        for (String part : header.split("[;,]")) {
            String t = part.trim();
            if (t.startsWith(name + "=")) {
                return t.substring(name.length() + 1).replace("\"", "");
            }
        }
        return null;
    }

    /** Web Push "aesgcm" (draft-ietf-webpush-encryption-04), one record. */
    static byte[] decryptAesgcm(byte[] body, String cryptoKey, String encryption, byte[] privPkcs8, byte[] pubX509, byte[] auth) throws Exception {
        byte[] salt = unb64u(param(encryption, "salt"));
        byte[] asPub = unb64u(param(cryptoKey, "dh"));
        KeyFactory kf = KeyFactory.getInstance("EC");
        PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(privPkcs8));
        ECPublicKey uaPubKey = (ECPublicKey) kf.generatePublic(new X509EncodedKeySpec(pubX509));
        byte[] uaPub = uncompressed(uaPubKey);
        ECPoint w = new ECPoint(new BigInteger(1, java.util.Arrays.copyOfRange(asPub, 1, 33)), new BigInteger(1, java.util.Arrays.copyOfRange(asPub, 33, 65)));
        PublicKey serverKey = kf.generatePublic(new ECPublicKeySpec(w, uaPubKey.getParams()));
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(priv);
        ka.doPhase(serverKey, true);
        byte[] secret = ka.generateSecret();

        byte[] ikm = hkdf(auth, secret, concat("Content-Encoding: auth\0".getBytes(StandardCharsets.US_ASCII)), 32);
        ByteArrayOutputStream ctx = new ByteArrayOutputStream();
        ctx.write("P-256\0".getBytes(StandardCharsets.US_ASCII));
        ctx.write(0);
        ctx.write(uaPub.length);
        ctx.write(uaPub);
        ctx.write(0);
        ctx.write(asPub.length);
        ctx.write(asPub);
        byte[] context = ctx.toByteArray();
        byte[] cek = hkdf(salt, ikm, concat("Content-Encoding: aesgcm\0".getBytes(StandardCharsets.US_ASCII), context), 16);
        byte[] nonce = hkdf(salt, ikm, concat("Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII), context), 12);

        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
        byte[] padded = c.doFinal(body);
        int pad = ((padded[0] & 0xff) << 8) | (padded[1] & 0xff);
        return java.util.Arrays.copyOfRange(padded, 2 + pad, padded.length);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.write(p, 0, p.length);
        }
        return o.toByteArray();
    }

    private static byte[] hkdf(byte[] salt, byte[] ikm, byte[] info, int len) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        mac.update(info);
        mac.update((byte) 1);
        return java.util.Arrays.copyOf(mac.doFinal(), len);
    }

    private static String post(String url, String json) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        try (OutputStream o = c.getOutputStream()) {
            o.write(json.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            in.close();
        }
        c.disconnect();
        return out.toString("UTF-8");
    }
}
