package dev.prreview.admin;
import javax.crypto.*;
import javax.crypto.spec.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
public final class SecretCipher {
    private final SecretKeySpec key;
    private final SecureRandom random=new SecureRandom();
    public SecretCipher(String master) {
        try {
            byte[] bytes=Base64.getDecoder().decode(master==null?"":master);
            if(bytes.length!=32) throw new IllegalArgumentException();
            key=new SecretKeySpec(bytes,"AES");
        } catch(IllegalArgumentException e) { throw new IllegalStateException("APP_MASTER_KEY 必须为 32 字节随机密钥的 Base64"); }
    }
    public String encrypt(String value,String purpose) {
        if(value==null || value.isEmpty()) return "";
        try {
            byte[] iv=new byte[12]; random.nextBytes(iv);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,key,new GCMParameterSpec(128,iv));
            cipher.updateAAD(purpose.getBytes(StandardCharsets.UTF_8));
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
            cipher.updateAAD(purpose.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(packed,12,packed.length-12),StandardCharsets.UTF_8);
        } catch(GeneralSecurityException|IllegalArgumentException e) { throw new IllegalStateException("配置解密失败，请核对主密钥与数据卷"); }
    }
}
