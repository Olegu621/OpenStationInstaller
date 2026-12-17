package dev.openstation.installer;

import android.util.Base64;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;

import javax.crypto.Cipher;

/**
 * RSA key used for the ADB authentication handshake.
 * The private key never leaves the phone; the station shows the usual
 * "Allow USB debugging?" dialog the first time this key is used.
 */
final class AdbCrypto {
    private static final String IDENTITY = "openstation@android";
    private static final byte[] SHA1_DIGEST_INFO_PREFIX = {
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a,
            0x05, 0x00, 0x04, 0x14
    };

    /**
     * Wire format of an ADB public key (system/core/libcrypto_utils/android_pubkey.h):
     * u32 modulus_size_words, u32 n0inv, 256-byte modulus (LE), 256-byte rr = R^2 mod N
     * (LE, R = 2^2048), u32 exponent. adbd_auth.cpp hands the AUTH payload to
     * android_pubkey_decode(), which accepts exactly these 524 bytes and rejects any
     * modulus_size_words != 64. A base64 X.509 SubjectPublicKeyInfo never authenticates.
     */
    private static final int ANDROID_PUBKEY_ENCODED_SIZE = 524;
    private static final int ANDROID_PUBKEY_MODULUS_BYTES = 256;
    private static final int ANDROID_PUBKEY_MODULUS_SIZE_WORDS = 64;
    private static final int ANDROID_PUBKEY_EXPONENT = 65537;

    private final KeyPair keyPair;

    private AdbCrypto(KeyPair keyPair) {
        this.keyPair = keyPair;
    }

    static AdbCrypto loadOrCreate(File dir) throws Exception {
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Не удалось создать каталог для ADB-ключа");
        }
        File privFile = new File(dir, "adbkey.pkcs8");
        File pubFile = new File(dir, "adbkey.x509");
        KeyFactory kf = KeyFactory.getInstance("RSA");

        if (privFile.isFile() && privFile.length() > 0) {
            try {
                byte[] privDer = readAll(privFile);
                PrivateKey privateKey = kf.generatePrivate(new PKCS8EncodedKeySpec(privDer));
                PublicKey publicKey;
                if (pubFile.isFile() && pubFile.length() > 0) {
                    publicKey = kf.generatePublic(new X509EncodedKeySpec(readAll(pubFile)));
                } else {
                    RSAPrivateCrtKey crt = (RSAPrivateCrtKey) privateKey;
                    publicKey = kf.generatePublic(new RSAPublicKeySpec(crt.getModulus(), crt.getPublicExponent()));
                }
                KeyPair kp = new KeyPair(publicKey, privateKey);
                encodeAndroidPubkey(kp.getPublic()); // legacy/exotic keys cannot be used by adbd
                return new AdbCrypto(kp);
            } catch (Exception ignored) {
                // Corrupted or legacy key: regenerate.
            }
        }

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair kp = generator.generateKeyPair();
        writeAll(privFile, kp.getPrivate().getEncoded());
        writeAll(pubFile, kp.getPublic().getEncoded());
        return new AdbCrypto(kp);
    }

    String publicKeyString() {
        return Base64.encodeToString(encodeAndroidPubkey(keyPair.getPublic()), Base64.NO_WRAP)
                + " " + IDENTITY;
    }

    /** Marshals an RSA public key exactly as adb does for ~/.android/adbkey.pub. */
    static byte[] encodeAndroidPubkey(PublicKey publicKey) {
        if (!(publicKey instanceof RSAPublicKey)) {
            throw new IllegalArgumentException("ADB-ключ должен быть RSA");
        }
        RSAPublicKey rsa = (RSAPublicKey) publicKey;
        BigInteger modulus = rsa.getModulus();
        BigInteger exponent = rsa.getPublicExponent();
        if (modulus.bitLength() != 2048) {
            throw new IllegalArgumentException("ADB-ключ должен быть RSA-2048, получено "
                    + modulus.bitLength() + " бит");
        }
        if (!BigInteger.valueOf(ANDROID_PUBKEY_EXPONENT).equals(exponent)) {
            throw new IllegalArgumentException("ADB-ключ должен иметь экспоненту 65537");
        }
        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        long n0inv = two32.subtract(modulus.mod(two32).modInverse(two32)).mod(two32).longValue();
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(modulus);

        byte[] blob = new byte[ANDROID_PUBKEY_ENCODED_SIZE];
        putIntLe(blob, 0, ANDROID_PUBKEY_MODULUS_SIZE_WORDS);
        putIntLe(blob, 4, (int) n0inv);
        System.arraycopy(toLittleEndian(modulus, ANDROID_PUBKEY_MODULUS_BYTES), 0,
                blob, 8, ANDROID_PUBKEY_MODULUS_BYTES);
        System.arraycopy(toLittleEndian(rr, ANDROID_PUBKEY_MODULUS_BYTES), 0,
                blob, 8 + ANDROID_PUBKEY_MODULUS_BYTES, ANDROID_PUBKEY_MODULUS_BYTES);
        putIntLe(blob, 8 + 2 * ANDROID_PUBKEY_MODULUS_BYTES, ANDROID_PUBKEY_EXPONENT);
        return blob;
    }

    private static byte[] toLittleEndian(BigInteger value, int size) {
        byte[] bigEndian = value.toByteArray();
        int first = 0;
        while (first < bigEndian.length && bigEndian[first] == 0) {
            first++;
        }
        int length = bigEndian.length - first;
        if (length > size) {
            throw new IllegalArgumentException("Число не помещается в " + size + " байт");
        }
        byte[] out = new byte[size];
        for (int i = 0; i < length; i++) {
            out[i] = bigEndian[bigEndian.length - 1 - i];
        }
        return out;
    }

    private static void putIntLe(byte[] b, int off, int value) {
        b[off] = (byte) (value & 0xff);
        b[off + 1] = (byte) ((value >>> 8) & 0xff);
        b[off + 2] = (byte) ((value >>> 16) & 0xff);
        b[off + 3] = (byte) ((value >>> 24) & 0xff);
    }

    String keyFingerprint() {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(base64Bytes());
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < digest.length; i++) {
                if (i > 0) sb.append(':');
                sb.append(String.format("%02X", digest[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return "?";
        }
    }

    private byte[] base64Bytes() {
        return Base64.encodeToString(encodeAndroidPubkey(keyPair.getPublic()), Base64.NO_WRAP)
                .getBytes();
    }

    /**
     * ADB signs the 20-byte auth token exactly as if it were an already
     * computed SHA-1 digest: RSA PKCS#1 v1.5 over DigestInfo(token).
     */
    byte[] signToken(byte[] token) throws Exception {
        byte[] digest = token;
        if (token.length != 20) {
            digest = MessageDigest.getInstance("SHA-1").digest(token);
        }
        byte[] message = new byte[SHA1_DIGEST_INFO_PREFIX.length + digest.length];
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, message, 0, SHA1_DIGEST_INFO_PREFIX.length);
        System.arraycopy(digest, 0, message, SHA1_DIGEST_INFO_PREFIX.length, digest.length);
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, keyPair.getPrivate());
        return cipher.doFinal(message);
    }

    private static byte[] readAll(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] data = new byte[(int) f.length()];
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off != data.length) {
                byte[] copy = new byte[off];
                System.arraycopy(data, 0, copy, 0, off);
                return copy;
            }
            return data;
        }
    }

    private static void writeAll(File f, byte[] data) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
            out.getFD().sync();
        }
    }
}
