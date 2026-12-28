import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Signs a companion release. Runs from source on JDK 17 or newer, with nothing to build:
 *
 *   java ReleaseSign.java new-key                      prints a new key. Capture it, never show it.
 *   java ReleaseSign.java public                       reads the key on stdin, prints its public half
 *   java ReleaseSign.java sign VERSION BUILD PUBLIC MANIFEST PLATFORM FILE [PLATFORM FILE ...]
 *                                                      reads the key on stdin, writes the signed manifest
 *
 * The key is only ever read from stdin, so that it is in no file and on no command line.
 * It is one line: the PKCS#8 P-256 private key in base64, a dot, and the public half (x and y) in hex.
 */
class ReleaseSign {
    public static void main(String[] args) throws Exception {
        String command = args.length == 0 ? "" : args[0];
        if (command.equals("new-key") && args.length == 1) {
            System.out.println(newKey());
        } else if (command.equals("public") && args.length == 1) {
            System.out.println(Key.fromStdin().publicHex());
        } else if (command.equals("sign") && args.length >= 7 && args.length % 2 == 1) {
            sign(args[1], Long.parseLong(args[2]), args[3], Path.of(args[4]), Arrays.copyOfRange(args, 5, args.length));
        } else {
            fail("usage: new-key | public | sign VERSION BUILD PUBLIC MANIFEST PLATFORM FILE [PLATFORM FILE ...]");
        }
    }

    private static String newKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = generator.generateKeyPair();
        ECPoint point = ((ECPublicKey) pair.getPublic()).getW();
        return Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded())
            + "." + hex32(point.getAffineX()) + hex32(point.getAffineY());
    }

    private static void sign(String version, long build, String publicHex, Path manifest, String[] platformsAndFiles)
        throws Exception {
        if (!version.matches("[A-Za-z0-9._-]+") || build <= 0) fail("bad version or build number");
        Key key = Key.fromStdin();
        if (!key.publicHex().equalsIgnoreCase(publicHex)) {
            fail("this key is not the one the companion was built with");
        }
        Map<String, String> files = new LinkedHashMap<>();
        for (int i = 0; i < platformsAndFiles.length; i += 2) {
            String platform = platformsAndFiles[i];
            Path file = Path.of(platformsAndFiles[i + 1]);
            if (!platform.matches("[a-z0-9-]+") || files.containsKey(platform)) fail("bad platform " + platform);
            byte[] bytes = Files.readAllBytes(file);
            String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            // The companion builds the same text: CompanionRelease.signedText.
            String signedText = "companion-release\n" + version + "\n" + build + "\n" + platform + "\n" + sha256 + "\n" + bytes.length;
            String signature = Base64.getEncoder().encodeToString(key.sign(signedText.getBytes(StandardCharsets.UTF_8)));
            files.put(platform, """
                "%s":{"name":"%d/%s","sha256":"%s","size":%d,"signature":"%s"}""".formatted(
                platform, build, file.getFileName(), sha256, bytes.length, signature));
        }
        Files.writeString(manifest, """
            {"version":"%s","build":%d,"files":{%s}}
            """.formatted(version, build, String.join(",", files.values())));
    }

    private record Key(PrivateKey privateKey, String publicHex) {
        static Key fromStdin() throws IOException {
            String text = new String(System.in.readAllBytes(), StandardCharsets.ISO_8859_1).replaceAll("[^A-Za-z0-9+/=.]", "");
            Key key = null;
            try {
                String[] parts = text.split("\\.");
                if (parts.length == 2 && parts[1].length() == 128) {
                    byte[] pkcs8 = Base64.getDecoder().decode(parts[0]);
                    key = new Key(KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(pkcs8)), parts[1]);
                    key.sign(new byte[] {1});
                }
            } catch (Exception e) {
                // The cause could quote the key, so it is not printed.
                key = null;
            }
            if (key == null) fail("the key on stdin is missing or damaged");
            return key;
        }

        /** Signs and checks the result against the public half, so that a damaged key never signs a release. */
        byte[] sign(byte[] data) throws Exception {
            Signature signer = Signature.getInstance("SHA256withECDSAinP1363Format");
            signer.initSign(privateKey);
            signer.update(data);
            byte[] signature = signer.sign();
            signer.initVerify(publicKey());
            signer.update(data);
            if (!signer.verify(signature)) throw new IllegalStateException("the two halves of the key do not match");
            return signature;
        }

        private PublicKey publicKey() throws Exception {
            ECPoint point = new ECPoint(new BigInteger(publicHex.substring(0, 64), 16), new BigInteger(publicHex.substring(64), 16));
            var curve = ((java.security.interfaces.ECPrivateKey) privateKey).getParams();
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, curve));
        }
    }

    private static String hex32(BigInteger value) {
        return "%064x".formatted(value);
    }

    private static void fail(String message) {
        System.err.println("release-sign: " + message);
        System.exit(1);
    }
}
