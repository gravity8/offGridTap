package com.offgridtap.platform.keys;

import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.RootKey;
import com.offgridtap.protocol.message.InvalidMessageException;
import com.offgridtap.protocol.message.KeyList;
import com.offgridtap.protocol.message.Signed;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The trusted-key list the platform serves to phones, signed by the root. Phones accept
 * OffGridTap keys only from it. When the issuer keys change (a new purpose, a rotation, a
 * revocation) a new list is signed with a higher version; otherwise the stored list is served
 * unchanged, so its version never moves backwards.
 */
public final class SignedKeyList {

    private final Signed envelope;
    private final RootKey root;

    private SignedKeyList(Signed envelope, RootKey root) {
        this.envelope = envelope;
        this.root = root;
    }

    /** Sandbox: re-signs with the local root whenever the issuer keys differ from the stored list. */
    public static SignedKeyList publish(IssuerKeys issuer, LocalRootKey rootKey, Path listFile, Clock clock)
            throws IOException {
        RootKey root = rootKey.publicKey();
        List<KeyList.Entry> current = new ArrayList<>();
        for (IssuerKeys.PublicEntry e : issuer.publicKeys()) {
            current.add(new KeyList.Entry(e.keyId(), P256.encodePublicKey(e.publicKey()), e.purpose(), e.revoked()));
        }
        long version = 1;
        if (Files.exists(listFile)) {
            try {
                Signed stored = Signed.decode(Files.readAllBytes(listFile));
                KeyList list = KeyList.verify(stored, root);
                if (sameEntries(list.entries(), current)) {
                    return new SignedKeyList(stored, root);
                }
                version = list.version() + 1;
            } catch (InvalidMessageException e) {
                throw new IOException("stored key list is not valid under the root key", e);
            }
        }
        Signed signed = rootKey.sign(KeyList.body(version, clock.instant().getEpochSecond(), current,
                root.keyId()));
        Files.createDirectories(listFile.toAbsolutePath().getParent());
        Files.write(listFile, signed.encoded());
        return new SignedKeyList(signed, root);
    }

    private static boolean sameEntries(List<KeyList.Entry> a, List<KeyList.Entry> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            KeyList.Entry x = a.get(i);
            KeyList.Entry y = b.get(i);
            if (!Arrays.equals(x.keyId(), y.keyId()) || !Arrays.equals(x.publicKey(), y.publicKey())
                    || x.purpose() != y.purpose() || x.revoked() != y.revoked()) {
                return false;
            }
        }
        return true;
    }

    /** The signed envelope bytes served to phones. */
    public byte[] envelope() {
        return envelope.encoded();
    }

    public RootKey root() {
        return root;
    }
}
