package com.offgridtap.platform.keys;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.TrustedKeys;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.Signed;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalIssuerKeysTest {

    @TempDir
    Path dir;

    @Test
    void keysSurviveARestartAndTheFileIsOwnerOnly() throws Exception {
        Path file = dir.resolve("secrets/issuer-keys.properties");
        LocalIssuerKeys first = LocalIssuerKeys.loadOrCreate(file);
        LocalIssuerKeys second = LocalIssuerKeys.loadOrCreate(file);
        assertEquals(IssuerKeys.Environment.SANDBOX, second.environment());
        for (Purpose p : Purpose.values()) {
            assertArrayEquals(first.keyId(p), second.keyId(p));
        }
        assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(file));
    }

    // One key per job: a stamp key must not verify as a batch key, and the key list a phone
    // receives says which is which.
    @Test
    void eachPurposeHasItsOwnKey() throws Exception {
        LocalIssuerKeys keys = LocalIssuerKeys.generate(IssuerKeys.Environment.SANDBOX);
        TrustedKeys.Builder b = TrustedKeys.builder();
        for (IssuerKeys.PublicEntry e : keys.publicKeys()) {
            b.add(e.keyId(), e.publicKey(), e.purpose());
        }
        TrustedKeys trusted = b.build();
        Signed s = keys.sign(Purpose.STAMP, new byte[] {(byte) 0xa0});
        assertNotNull(trusted.keyFor(keys.keyId(Purpose.STAMP), Purpose.STAMP));
        assertTrue(s.isSignedBy(trusted.keyFor(keys.keyId(Purpose.STAMP), Purpose.STAMP)));
        assertNull(trusted.keyFor(keys.keyId(Purpose.STAMP), Purpose.BATCH));
        assertFalse(s.isSignedBy(trusted.keyFor(keys.keyId(Purpose.BATCH), Purpose.BATCH)));
        assertTrue(P256.isCanonical(s.signature()));
    }
}
