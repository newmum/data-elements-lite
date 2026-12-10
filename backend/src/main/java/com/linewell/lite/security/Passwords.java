package com.linewell.lite.security;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public final class Passwords {
  private static final int ROUNDS = 210000;

  private Passwords() {}

  public static String hash(String password) {
    byte[] salt = new byte[24];
    new SecureRandom().nextBytes(salt);
    return ROUNDS
        + ":"
        + Base64.getEncoder().encodeToString(salt)
        + ":"
        + Base64.getEncoder().encodeToString(derive(password, salt, ROUNDS));
  }

  public static boolean matches(String password, String stored) {
    try {
      var parts = stored.split(":");
      int rounds = Integer.parseInt(parts[0]);
      if (rounds < 100000 || rounds > 1000000) return false;
      return MessageDigest.isEqual(
          Base64.getDecoder().decode(parts[2]),
          derive(password, Base64.getDecoder().decode(parts[1]), rounds));
    } catch (RuntimeException error) {
      return false;
    }
  }

  private static byte[] derive(String password, byte[] salt, int rounds) {
    var spec = new PBEKeySpec(password.toCharArray(), salt, rounds, 256);
    try {
      return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
    } catch (Exception error) {
      throw new IllegalStateException("Password derivation unavailable");
    } finally {
      spec.clearPassword();
    }
  }
}
