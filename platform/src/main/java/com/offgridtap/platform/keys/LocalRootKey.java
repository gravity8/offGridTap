package com.offgridtap.platform.keys;

import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.RootKey;
import com.offgridtap.protocol.message.InvalidMessageException;
import com.offgridtap.protocol.message.Signed;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPrivateKeySpec;
import java.util.HexFormat;
import java.util.Properties;

/**
 * Sandbox only: the root key in a local, gitignored file next to the issuer keys. The root signs
 * nothing but key lists. In production it lives offline (a key ceremony) and the platform only
 * serves a key list signed there; that path is not built yet, and production refuses to start
 * without it.
 */
public final class LocalRootKey {

    private static final HexFormat HEX = HexFormat.of();

    private final byte[] keyId;
    private final KeyPair pair;

    private LocalRootKey(byte[] keyId, KeyPair pair) {
        this.keyId = keyId;
        this.pair = pair;
    }

    public static LocalRootKey loadOrCreate(Path file) throws IOException, GeneralSecurityException {
        if (Files.exists(file)) {
            Properties props = new Properties();
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                props.load(r);
            }
            AlgorithmParameters ap = AlgorithmParameters.getInstance("EC");
            ap.init(new ECGenParameterSpec("secp256r1"));
            PrivateKey priv = KeyFactory.getInstance("EC").generatePrivate(new ECPrivateKeySpec(
                    new BigInteger(1, HEX.parseHex(props.getProperty("root.private"))),
                    ap.getParameterSpec(ECParameterSpec.class)));
            ECPublicKey pub = P256.decodePublicKey(HEX.parseHex(props.getProperty("root.public")));
            return new LocalRootKey(HEX.parseHex(props.getProperty("root.id")), new KeyPair(pub, priv));
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        byte[] id = new byte[8];
        new SecureRandom().nextBytes(id);
        LocalRootKey k = new LocalRootKey(id, g.generateKeyPair());
        Properties props = new Properties();
        props.setProperty("root.id", HEX.formatHex(id));
        props.setProperty("root.public", HEX.formatHex(P256.encodePublicKey((ECPublicKey) k.pair.getPublic())));
        props.setProperty("root.private", HEX.formatHex(((ECPrivateKey) k.pair.getPrivate()).getS().toByteArray()));
        Files.createDirectories(file.toAbsolutePath().getParent());
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            props.store(w, "OffGridTap SANDBOX root key. PRIVATE. Gitignored. Never commit or share.");
        }
        return k;
    }

    public RootKey publicKey() {
        return new RootKey(keyId, (ECPublicKey) pair.getPublic());
    }

    Signed sign(byte[] body) {
        try {
            return Signed.of(body, P256.sign(pair.getPrivate(), body));
        } catch (GeneralSecurityException | InvalidMessageException e) {
            throw new IllegalStateException("root signing failed", e);
        }
    }
}
