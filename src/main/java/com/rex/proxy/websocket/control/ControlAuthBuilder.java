package com.rex.proxy.websocket.control;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * WebSocket control auth credential builder
 *
 * CREDENTIAL = HMAC.init(SECRET).update(NONCE).update(address).update(port)
 *
 */
public class ControlAuthBuilder {

    private static final Logger sLogger = LoggerFactory.getLogger(ControlAuthBuilder.class);

    public String mAlgorithm = "HmacSHA256";
    public String mSecret;
    public byte[] mNonce;

    public String mAddress;
    public Integer mPort;

    public ControlAuthBuilder setAlgorithm(String algorithm) {
        mAlgorithm = algorithm;
        return this;
    }

    public ControlAuthBuilder setSecret(String secret) {
        mSecret = secret;
        return this;
    }

    public ControlAuthBuilder setNonce(String nonce64) {
        mNonce = Base64.getDecoder().decode(nonce64);
        return this;
    }

    public ControlAuthBuilder setNonce(byte[] nonce) {
        mNonce = nonce;
        return this;
    }

    public ControlAuthBuilder setAddress(String address) {
        mAddress = address;
        return this;
    }

    public ControlAuthBuilder setPort(int port) {
        mPort = port;
        return this;
    }

    public String build() {
        String credential = null;
        try {
            Mac hmac = Mac.getInstance(mAlgorithm);
            hmac.init(new SecretKeySpec(mSecret.getBytes(StandardCharsets.UTF_8), mAlgorithm));
            hmac.update(mNonce);

            // For authorization token, only secret and nonce are used
            // For request token (backward compatibility), address and port are also included
            if (mAddress != null && mPort != null) {
                hmac.update(mAddress.getBytes(StandardCharsets.UTF_8));
                hmac.update(ByteBuffer.allocate(Integer.BYTES).putInt(mPort).array());
            }

            credential = Base64.getEncoder().encodeToString(hmac.doFinal());
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            sLogger.warn("Failed to build auth credential - {}", ex.getMessage());
        }
        return credential;
    }

    /**
     * Compare a stored Base64 credential with a received token in constant time.
     * A missing, non Base64 or differently sized token is treated as a mismatch.
     */
    public static boolean matches(String expected, String provided) {
        if (expected == null || provided == null) {
            return false;
        }
        try {
            byte[] expectedBytes = Base64.getDecoder().decode(expected);
            byte[] providedBytes = Base64.getDecoder().decode(provided);
            return MessageDigest.isEqual(expectedBytes, providedBytes);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
