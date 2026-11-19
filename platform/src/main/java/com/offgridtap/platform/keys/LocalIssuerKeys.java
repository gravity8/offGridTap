package com.offgridtap.platform.keys;

import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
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
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Issuer keys kept in a local properties file. The file holds private keys, so it lives under a
 * gitignored path and is created with owner-only permissions. Development and tests only;
 * production uses KMS.
 */
public final class LocalIssuerKeys implements IssuerKeys {

    private static final HexFormat HEX = HexFormat.of();

    private final Environment environment;
    private final Map<Purpose, byte[]> ids = new EnumMap<>(Purpose.class);
    private final Map<Purpose, KeyPair> pairs = new EnumMap<>(Purpose.class);
    private boolean added;

    private LocalIssuerKeys(Environment environment) {
        this.environment = environment;
    }

    /** Loads the file, or creates fresh sandbox keys there if it doesn't exist. */
    public static LocalIssuerKeys loadOrCreate(Path file) throws IOException, GeneralSecurityException {
        if (Files.exists(file)) {
            LocalIssuerKeys k = load(file);
            if (k.added) {
                k.save(file); // a purpose added since the file was written got a fresh key
            }
            return k;
        }
        LocalIssuerKeys k = generate(Environment.SANDBOX);
        k.save(file);
        return k;
    }

    public static LocalIssuerKeys generate(Environment environment) throws GeneralSecurityException {
        LocalIssuerKeys k = new LocalIssuerKeys(environment);
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        SecureRandom random = new SecureRandom();
        for (Purpose p : Purpose.values()) {
            byte[] id = new byte[8];
            random.nextBytes(id);
            k.ids.put(p, id);
            k.pairs.put(p, g.generateKeyPair());
        }
        return k;
    }

    static LocalIssuerKeys load(Path file) throws IOException, GeneralSecurityException {
        Properties props = new Properties();
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(r);
        }
        LocalIssuerKeys k = new LocalIssuerKeys(Environment.valueOf(props.getProperty("environment")));
        AlgorithmParameters ap = AlgorithmParameters.getInstance("EC");
        ap.init(new ECGenParameterSpec("secp256r1"));
        ECParameterSpec params = ap.getParameterSpec(ECParameterSpec.class);
        for (Purpose p : Purpose.values()) {
            String prefix = p.name().toLowerCase() + ".";
            if (props.getProperty(prefix + "private") == null) {
                byte[] id = new byte[8];
                new SecureRandom().nextBytes(id);
                KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
                g.initialize(new ECGenParameterSpec("secp256r1"));
                k.ids.put(p, id);
                k.pairs.put(p, g.generateKeyPair());
                k.added = true;
                continue;
            }
            PrivateKey priv = KeyFactory.getInstance("EC").generatePrivate(
                    new ECPrivateKeySpec(new BigInteger(1, HEX.parseHex(props.getProperty(prefix + "private"))), params));
            ECPublicKey pub = P256.decodePublicKey(HEX.parseHex(props.getProperty(prefix + "public")));
            k.ids.put(p, HEX.parseHex(props.getProperty(prefix + "id")));
            k.pairs.put(p, new KeyPair(pub, priv));
        }
        return k;
    }

    void save(Path file) throws IOException {
        Properties props = new Properties();
        props.setProperty("environment", environment.name());
        for (Purpose p : Purpose.values()) {
            String prefix = p.name().toLowerCase() + ".";
            props.setProperty(prefix + "id", HEX.formatHex(ids.get(p)));
            props.setProperty(prefix + "public", HEX.formatHex(P256.encodePublicKey((ECPublicKey) pairs.get(p).getPublic())));
            byte[] s = ((ECPrivateKey) pairs.get(p).getPrivate()).getS().toByteArray();
            props.setProperty(prefix + "private", HEX.formatHex(s));
        }
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Files.deleteIfExists(file);
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            props.store(w, "OffGridTap issuer keys. PRIVATE. Gitignored. Never commit or share.");
        }
    }

    @Override
    public Environment environment() {
        return environment;
    }

    @Override
    public byte[] keyId(Purpose purpose) {
        return ids.get(purpose).clone();
    }

    @Override
    public Signed sign(Purpose purpose, byte[] body) {
        try {
            return Signed.of(body, P256.sign(pairs.get(purpose).getPrivate(), body));
        } catch (GeneralSecurityException | InvalidMessageException e) {
            throw new IllegalStateException("signing with the " + purpose + " key failed", e);
        }
    }

    @Override
    public List<PublicEntry> publicKeys() {
        List<PublicEntry> out = new ArrayList<>();
        for (Purpose p : Purpose.values()) {
            out.add(new PublicEntry(ids.get(p).clone(), (ECPublicKey) pairs.get(p).getPublic(), p, false));
        }
        return out;
    }
}
