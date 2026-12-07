import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;
import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.List;

class Sign {
    public static void main(String[] args) throws Exception {
        char[] password = "android".toCharArray();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var input = new FileInputStream(args[2])) { keys.load(input, password); }
        var certificate = (X509Certificate) keys.getCertificate("androiddebugkey");
        var key = (PrivateKey) keys.getKey("androiddebugkey", password);
        var signer = new ApkSigner.SignerConfig.Builder("ANDROIDDEBUGKEY", key, List.of(certificate)).build();
        File signed = new File(args[1]);
        new ApkSigner.Builder(List.of(signer))
            .setInputApk(new File(args[0])).setOutputApk(signed)
            .setV1SigningEnabled(false).setV2SigningEnabled(true).setV3SigningEnabled(true).build().sign();
        var result = new ApkVerifier.Builder(signed).build().verify();
        if (!result.isVerified() || !result.isVerifiedUsingV3Scheme()) {
            throw new IllegalStateException(result.getErrors().toString());
        }
        System.out.println("APK signature verified");
    }
}

