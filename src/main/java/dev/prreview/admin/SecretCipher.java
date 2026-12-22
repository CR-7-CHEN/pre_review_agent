package dev.prreview.admin;
import javax.crypto.*;
import javax.crypto.spec.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
public final class SecretCipher {
    private final SecretKeySpec key;
    private final SecureRandom random=new SecureRandom();
    private final String scope;
    public SecretCipher(String master) {
        scope="";
        try {
            byte[] bytes=Base64.getDecoder().decode(master==null?"":master);
            if(bytes.length!=32) throw new IllegalArgumentException();
            key=new SecretKeySpec(bytes,"AES");
        } catch(IllegalArgumentException e) { throw new IllegalStateException("APP_MASTER_KEY 必须为 32 字节随机密钥的 Base64"); }
    }
    private SecretCipher(SecretKeySpec key,String scope) { this.key=key; this.scope=scope; }
    /** 把空间编号写进附加认证数据，密文挪到别的空间就无法解密；首个空间沿用旧格式。 */
    public SecretCipher forSpace(int id) { return id==1?new SecretCipher(key,""):new SecretCipher(key,"space:"+id+":"); }
    /** 带密钥的单向摘要，用于按值查找加密保存的内容；同一用途下相同的值结果相同。 */
    public String fingerprint(String value,String purpose) {
        try {
            byte[] derived=hmac(key.getEncoded(),"pr-review-agent:fingerprint");
            return HexFormat.of().formatHex(hmac(derived,scope+purpose+"\0"+value));
        } catch(GeneralSecurityException e) { throw new IllegalStateException("摘要计算失败"); }
    }
    private static byte[] hmac(byte[] key,String text) throws GeneralSecurityException {
        Mac mac=Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(key,"HmacSHA256"));
        return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
    }
    public String encrypt(String value,String purpose) {
        if(value==null || value.isEmpty()) return "";
        try {
            byte[] iv=new byte[12]; random.nextBytes(iv);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,key,new GCMParameterSpec(128,iv));
            cipher.updateAAD((scope+purpose).getBytes(StandardCharsets.UTF_8));
            byte[] ciphertext=cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
            byte[] packed=new byte[iv.length+ciphertext.length];
            System.arraycopy(iv,0,packed,0,iv.length); System.arraycopy(ciphertext,0,packed,iv.length,ciphertext.length);
            return Base64.getEncoder().encodeToString(packed);
        } catch(GeneralSecurityException e) { throw new IllegalStateException("配置加密失败"); }
    }
    public String decrypt(String value,String purpose) {
        if(value==null || value.isEmpty()) return "";
        try {
            byte[] packed=Base64.getDecoder().decode(value);
            if(packed.length<28) throw new GeneralSecurityException();
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,key,new GCMParameterSpec(128,Arrays.copyOf(packed,12)));
            cipher.updateAAD((scope+purpose).getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(packed,12,packed.length-12),StandardCharsets.UTF_8);
        } catch(GeneralSecurityException|IllegalArgumentException e) { throw new IllegalStateException("配置解密失败，请核对主密钥与数据卷"); }
    }
}
