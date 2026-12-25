package app.gsmgw.adb;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Minimal DER encoder for a self-signed X.509 v3 certificate (SHA256withRSA).
 * adbd only uses the certificate as a carrier for our RSA public key during the
 * TLS handshake, so no extensions are needed. No third-party crypto library.
 */
public final class SelfSignedCert {
    private SelfSignedCert() {}

    private static final byte[] OID_SHA256_RSA = {0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b}; // 1.2.840.113549.1.1.11
    private static final byte[] OID_CN = {0x55, 0x04, 0x03}; // 2.5.4.3

    public static X509Certificate create(PublicKey pub, PrivateKey priv, String commonName,
                                         Date notBefore, Date notAfter) throws Exception {
        byte[] algId = seq(cat(tlv(0x06, OID_SHA256_RSA), new byte[]{0x05, 0x00}));
        byte[] name = seq(set(seq(cat(tlv(0x06, OID_CN), tlv(0x0c, commonName.getBytes(StandardCharsets.UTF_8))))));
        byte[] serialBytes = new BigInteger(63, new SecureRandom()).add(BigInteger.ONE).toByteArray();
        byte[] tbs = seq(cat(
                tlv(0xa0, tlv(0x02, new byte[]{0x02})),          // [0] EXPLICIT version v3
                tlv(0x02, serialBytes),                           // serialNumber
                algId,                                            // signature
                name,                                             // issuer
                seq(cat(time(notBefore), time(notAfter))),        // validity
                name,                                             // subject
                pub.getEncoded()                                  // subjectPublicKeyInfo (already DER)
        ));
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(priv);
        s.update(tbs);
        byte[] sig = s.sign();
        byte[] bitString = new byte[sig.length + 1];              // leading 0 = no unused bits
        System.arraycopy(sig, 0, bitString, 1, sig.length);
        byte[] der = seq(cat(tbs, algId, tlv(0x03, bitString)));
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
    }

    // UTCTime for years 1950..2049, GeneralizedTime otherwise (RFC 5280 4.1.2.5)
    private static byte[] time(Date d) {
        SimpleDateFormat y = new SimpleDateFormat("yyyy", Locale.US);
        y.setTimeZone(TimeZone.getTimeZone("UTC"));
        int year = Integer.parseInt(y.format(d));
        boolean utc = year >= 1950 && year < 2050;
        SimpleDateFormat f = new SimpleDateFormat(utc ? "yyMMddHHmmss'Z'" : "yyyyMMddHHmmss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(utc ? 0x17 : 0x18, f.format(d).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] seq(byte[] content) { return tlv(0x30, content); }
    private static byte[] set(byte[] content) { return tlv(0x31, content); }

    private static byte[] tlv(int tag, byte[] value) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        int len = value.length;
        if (len < 0x80) {
            o.write(len);
        } else {
            int n = 0;
            for (int t = len; t > 0; t >>= 8) n++;
            o.write(0x80 | n);
            for (int i = n - 1; i >= 0; i--) o.write((len >> (8 * i)) & 0xff);
        }
        o.write(value, 0, value.length);
        return o.toByteArray();
    }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }
}
