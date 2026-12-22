package peergos.android;

import android.content.Context;

import androidx.security.crypto.MasterKey;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.security.KeyStore;
import java.util.Optional;

import static org.junit.Assert.assertEquals;

/** Saved secrets outlive the Keystore key they were saved under after a restore or a move to a new device. Replaces
 *  the secrets the app under test has saved. */
@RunWith(AndroidJUnit4.class)
public class AndroidSecretStoreTest {

    @Test
    public void secretsWithoutTheirKeyAreDropped() throws Exception {
        Context ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        new AndroidSecretStore(ctx).put("peergos-test", "user:password", "before");

        KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
        keys.load(null);
        keys.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS);

        AndroidSecretStore store = new AndroidSecretStore(ctx);
        assertEquals(Optional.empty(), store.get("peergos-test", "user:password"));
        store.put("peergos-test", "user:password", "after");
        assertEquals(Optional.of("after"), new AndroidSecretStore(ctx).get("peergos-test", "user:password"));
        store.delete("peergos-test", "user:password");
    }
}
