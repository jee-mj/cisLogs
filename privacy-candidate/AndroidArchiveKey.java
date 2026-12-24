// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.UnrecoverableKeyException;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;

// Device-bound Android Keystore adapter; no raw archive key is persisted.
final class AndroidArchiveKey {
    enum Level { STRONGBOX, TEE, HARDWARE_UNKNOWN, SOFTWARE, UNKNOWN }
    private static final String STORE="AndroidKeyStore";
    private static final String ALIAS="cislogs.archive.v1";

    private static KeyStore store() throws GeneralSecurityException, IOException {
        KeyStore keyStore=KeyStore.getInstance(STORE);
        keyStore.load(null);
        return keyStore;
    }

    static boolean exists() throws GeneralSecurityException,IOException { return store().containsAlias(ALIAS); }

    static SecretKey requireExisting() throws GeneralSecurityException, IOException {
        Key key=store().getKey(ALIAS,null);
        if (!(key instanceof SecretKey)) throw new UnrecoverableKeyException("Device archive key unavailable");
        return (SecretKey)key;
    }

    // Only for a new device slot; an existing encrypted archive key is never replaced.
    static synchronized SecretKey createForEmptyArchive(boolean strongBox, boolean needsAuthentication)
            throws GeneralSecurityException, IOException {
        if(store().containsAlias(ALIAS)) throw new GeneralSecurityException("Archive key already exists");
        if(strongBox && Build.VERSION.SDK_INT<28) throw new GeneralSecurityException("StrongBox requires API 28");
        KeyGenParameterSpec.Builder spec=new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(needsAuthentication);
        // The archive key remains available to this application without a separate unlock prompt.
        if(strongBox)spec.setIsStrongBoxBacked(true);
        KeyGenerator generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,STORE);
        generator.init(spec.build());
        return generator.generateKey();
    }

    static Level level(SecretKey key) throws GeneralSecurityException {
        KeyInfo info=(KeyInfo)SecretKeyFactory.getInstance(key.getAlgorithm(),STORE).getKeySpec(key,KeyInfo.class);
        if(Build.VERSION.SDK_INT<31)return info.isInsideSecureHardware()?Level.HARDWARE_UNKNOWN:Level.SOFTWARE;
        switch(info.getSecurityLevel()) {
        case KeyProperties.SECURITY_LEVEL_STRONGBOX: return Level.STRONGBOX;
        case KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT: return Level.TEE;
        case KeyProperties.SECURITY_LEVEL_SOFTWARE: return Level.SOFTWARE;
        default: return Level.UNKNOWN;
        }
    }
}
