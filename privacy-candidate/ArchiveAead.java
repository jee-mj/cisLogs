// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

// Android platform AES-GCM.
final class ArchiveAead {
    private static final byte[] FORMAT = {'C','I','S','E',1};
    private static final int IV_BYTES = 12, TAG_BYTES = 16;
    private static final int MAX = (64 << 20) + (8 << 10);

    private static Cipher cipher(SecretKey key) throws GeneralSecurityException {
        if (key == null) throw new InvalidKeyException("Archive key unavailable; do not replace it");
        return Cipher.getInstance("AES/GCM/NoPadding");
    }

    static byte[] seal(SecretKey key, String recordId, byte[] payload) throws GeneralSecurityException {
        if (payload.length > MAX) throw new GeneralSecurityException("Oversized record");
        Cipher c = cipher(key);
        c.init(Cipher.ENCRYPT_MODE,key); // provider generates a fresh IV, including Android Keystore
        byte[] iv = c.getIV();
        if (iv == null || iv.length != IV_BYTES) throw new GeneralSecurityException("Unexpected IV");
        authenticate(c, recordId);
        byte[] encrypted = c.doFinal(payload);
        if (encrypted.length != payload.length + TAG_BYTES) throw new GeneralSecurityException("Unexpected tag size");
        return ByteBuffer.allocate(FORMAT.length+IV_BYTES+encrypted.length).put(FORMAT).put(iv).put(encrypted).array();
    }

    static byte[] open(SecretKey key, String recordId, byte[] record) throws GeneralSecurityException {
        int offset = FORMAT.length + IV_BYTES;
        if (record.length < offset+TAG_BYTES || record.length > offset+MAX+TAG_BYTES ||
                !Arrays.equals(FORMAT, Arrays.copyOf(record,FORMAT.length)))
            throw new GeneralSecurityException("Unsupported or incomplete record");
        Cipher c = cipher(key);
        c.init(Cipher.DECRYPT_MODE,key,new GCMParameterSpec(128,record,FORMAT.length,IV_BYTES));
        authenticate(c, recordId);
        // No bytes returned until the provider has verified the complete tag.
        return c.doFinal(record,offset,record.length-offset);
    }

    private static void authenticate(Cipher c, String recordId) throws GeneralSecurityException {
        if (recordId == null || !recordId.matches("[a-zA-Z0-9-]{1,64}"))
            throw new GeneralSecurityException("Invalid record ID");
        c.updateAAD(FORMAT);
        c.updateAAD(recordId.getBytes(StandardCharsets.US_ASCII));
    }
}
