package com.linewell.lite;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

@Component
public final class Secrets {
  private final byte[] key;
  private final SecureRandom random = new SecureRandom();

  public Secrets(LiteSettings settings) {
    try {
      key = Base64.getDecoder().decode(settings.masterKey());
    } catch (Exception error) {
      throw new IllegalArgumentException("LITE_MASTER_KEY must be an external Base64 AES key");
    }
    if (key.length != 32)
      throw new IllegalArgumentException("LITE_MASTER_KEY must contain exactly 32 bytes");
  }

  public String encrypt(String value, String scope) {
    try {
      byte[] iv = new byte[12];
      random.nextBytes(iv);
      Cipher c = cipher(Cipher.ENCRYPT_MODE, iv, scope);
      byte[] data = c.doFinal(value.getBytes(StandardCharsets.UTF_8));
      return "v1:"
          + Base64.getEncoder().encodeToString(iv)
          + ":"
          + Base64.getEncoder().encodeToString(data);
    } catch (Exception error) {
      throw new IllegalStateException("Credential encryption failed");
    }
  }

  public String decrypt(String value, String scope) {
    try {
      String[] pieces = value.split(":", -1);
      if (pieces.length != 3 || !pieces[0].equals("v1")) throw new IllegalArgumentException();
      return new String(
          cipher(Cipher.DECRYPT_MODE, Base64.getDecoder().decode(pieces[1]), scope)
              .doFinal(Base64.getDecoder().decode(pieces[2])),
          StandardCharsets.UTF_8);
    } catch (Exception error) {
      throw new ApiFailure(500, "连接凭据无法读取，请重新保存连接信息");
    }
  }

  private Cipher cipher(int mode, byte[] iv, String scope) throws Exception {
    Cipher result = Cipher.getInstance("AES/GCM/NoPadding");
    result.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
    result.updateAAD(scope.getBytes(StandardCharsets.UTF_8));
    return result;
  }
}
