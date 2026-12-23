package com.dayo.careround.authservice.utils;

import com.dayo.careround.authservice.exception.InvalidPhoneNumberException;

/** Turns what staff type into E.164 ("+2348031234567"), or refuses it. The message never repeats the number. */
import java.util.List;

public final class PhoneNumbers {

    private PhoneNumbers() {
    }

    public static String toE164(String input, String defaultCountryCode) {
        String s = input == null ? "" : input.strip().replace("(0)", "").replaceAll("[\\s().-]", "");
        if (s.startsWith("00")) {
            s = "+" + s.substring(2);
        } else if (s.startsWith("0")) {
            s = "+" + defaultCountryCode + s.substring(1);
        }
        // "234803 ..." without the plus, only at the length of a mobile number: anything else is ambiguous.
        if (s.matches(defaultCountryCode + "[1-9][0-9]{9}")) {
            s = "+" + s;
        }
        // "+234 0803 ..." is a common way to write it: the 0 only belongs in the national form.
        if (s.startsWith("+" + defaultCountryCode + "0")) {
            s = "+" + defaultCountryCode + s.substring(defaultCountryCode.length() + 2);
        }
        // Nigerian mobiles have 10 digits after +234, landlines 7 to 10; other countries are checked against E.164 only.
        if (!s.matches(s.startsWith("+234") ? "\\+234((70|80|81|90|91)[0-9]{8}|(?!70|80|81|90|91)[1-9][0-9]{6,9})" : "\\+[1-9][0-9]{7,14}")) {
            throw new InvalidPhoneNumberException("phone: must be a valid number, e.g. 08031234567 or +2348031234567");
        }
        return s;
    }

    /** Every way the same number may be stored by registrations from before E.164: "+234803...", "0803...", "234803...". */
    public static List<String> storedForms(String e164, String defaultCountryCode) {
        String prefix = "+" + defaultCountryCode;
        return e164.startsWith(prefix) ? List.of(e164, "0" + e164.substring(prefix.length()), e164.substring(1)) : List.of(e164);
    }

    /** The start of a number as typed in a search, in every form it may be stored; anything else only as typed. */
    public static List<String> startsOf(String typed, String defaultCountryCode) {
        for (String prefix : List.of("+" + defaultCountryCode, defaultCountryCode, "0")) {
            if (typed.startsWith(prefix) && typed.substring(prefix.length()).matches("[0-9]*")) {
                String rest = typed.substring(prefix.length());
                return List.of("+" + defaultCountryCode + rest, "0" + rest, defaultCountryCode + rest);
            }
        }
        return List.of(typed);
    }
}
