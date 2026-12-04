package com.pulse.connected.vehicle;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;

/** Generation, normalisation and hashing of vehicle claim codes. The raw code is never stored. */
public final class ClaimCodes {

    /** Crockford base32: no I, L, O or U, so a code read aloud or copied by hand is hard to get wrong. */
    private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final int LENGTH = 8;
    private static final SecureRandom RANDOM = new SecureRandom();

    private ClaimCodes() {
    }

    /** A fresh code in display form, {@code XXXX-XXXX}. */
    static String generate() {
        StringBuilder code = new StringBuilder(LENGTH + 1);
        for (int i = 0; i < LENGTH; i++) {
            if (i == LENGTH / 2) {
                code.append('-');
            }
            code.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return code.toString();
    }

    /** For seeding fixed, published demo codes: the stored hash of a code as typed in any form. */
    public static String hashOf(String code) {
        return hash(normalise(code));
    }

    /** Uppercases and removes dashes and whitespace, so typing habits do not matter. */
    static String normalise(String code) {
        return code.toUpperCase(Locale.ROOT).replaceAll("[-\\s\\u00A0]", "");
    }

    /** SHA-256, lowercase hex, of an already normalised code. */
    static String hash(String normalisedCode) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(normalisedCode.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }
}
