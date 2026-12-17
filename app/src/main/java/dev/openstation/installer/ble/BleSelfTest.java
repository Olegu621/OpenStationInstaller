package dev.openstation.installer.ble;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/**
 * Pure-Java self-test for the BLE framing and credential codec classes. No JUnit, no
 * Android dependencies: run {@link #run()} from a plain JVM (or an app startup check).
 *
 * <p>Returns {@code "OK"} on success or a failure description otherwise.
 */
public final class BleSelfTest {

    // "test".hashCode() == 3556498 (0x364492). The station's wire value is the signed
    // remainder modulo 32767: 3556498 % 32767 == 17662 (only used for UNKNOWN wifi type).
    private static final int TEST_SSID_HASH = 3556498;
    private static final int TEST_SSID_WIRE_HASH = 17662;

    // TLV record: wire type 2 (WPA), len 4 "test", len 2 "pw", len 0 token.
    private static final String EXPECTED_TLV_HEX = "02047465737402707700";
    private static final String EXPECTED_PLAINTEXT_JSON =
            "{\"plaintext\":\"AgR0ZXN0AnB3AA==\"}";

    private BleSelfTest() {
    }

    public static String run() {
        try {
            testFrameRoundtrip();
            testFrameLimits();
            testAssemblerGuards();
            testCredentials();
            testPlaintextJson();
            testWifiListMentions();
            testWifiListAssembly();
            testStatus();
            return "OK";
        } catch (Throwable t) {
            return "FAILED: " + t;
        }
    }

    private static void testFrameRoundtrip() throws IOException {
        int[] mtus = {23, 512};
        int[] sizes = {0, 1, 5, 20, 1000};
        for (int mtu : mtus) {
            for (int size : sizes) {
                byte[] payload = makePayload(size);
                List<byte[]> chunks = BleFrames.encode(payload, mtu);
                check(!chunks.isEmpty(), "encode returned no chunks (mtu=" + mtu + ", size=" + size + ")");

                byte[] first = chunks.get(0);
                check(first.length >= 5, "first chunk shorter than header (mtu=" + mtu + ", size=" + size + ")");
                check((first[0] & 0xFF) == BleFrames.VERSION,
                        "version byte " + (first[0] & 0xFF) + " (mtu=" + mtu + ", size=" + size + ")");
                int declared = ((first[1] & 0xFF) << 24)
                        | ((first[2] & 0xFF) << 16)
                        | ((first[3] & 0xFF) << 8)
                        | (first[4] & 0xFF);
                check(declared == size,
                        "declared length " + declared + " != " + size + " (mtu=" + mtu + ")");

                int expectedFirstLength = 5 + Math.min(size, mtu - 5);
                check(first.length == expectedFirstLength,
                        "first chunk length " + first.length + " != " + expectedFirstLength
                                + " (mtu=" + mtu + ", size=" + size + ")");
                int laterCap = Math.min(mtu - 5, 2048);
                for (int i = 1; i < chunks.size(); i++) {
                    int length = chunks.get(i).length;
                    check(length > 0, "empty later chunk (mtu=" + mtu + ", size=" + size + ")");
                    check(length <= laterCap,
                            "later chunk length " + length + " > " + laterCap
                                    + " (mtu=" + mtu + ", size=" + size + ")");
                }

                BleFrames.Assembler assembler = new BleFrames.Assembler();
                check(assembler.totalLength() == -1, "totalLength before append should be -1");
                check(!assembler.isComplete(), "assembler complete before append");
                for (byte[] chunk : chunks) {
                    assembler.append(chunk);
                }
                check(assembler.isComplete(), "assembler not complete (mtu=" + mtu + ", size=" + size + ")");
                check(assembler.totalLength() == size,
                        "assembler totalLength " + assembler.totalLength() + " != " + size);
                check(Arrays.equals(assembler.payload(), payload),
                        "roundtrip payload mismatch (mtu=" + mtu + ", size=" + size + ")");
            }
        }

        // Later write chunks are capped at 2048 even when the MTU is larger.
        byte[] big = makePayload(5000);
        List<byte[]> chunks = BleFrames.encode(big, 4096);
        check(chunks.size() == 2, "mtu 4096 / 5000 bytes: expected 2 chunks, got " + chunks.size());
        check(chunks.get(0).length == 5 + 4091,
                "mtu 4096 first chunk length " + chunks.get(0).length);
        check(chunks.get(1).length == 909,
                "mtu 4096 second chunk length " + chunks.get(1).length);
        check(chunks.get(1).length <= 2048, "later chunk exceeds 2048 cap");
        BleFrames.Assembler assembler = new BleFrames.Assembler();
        for (byte[] chunk : chunks) {
            assembler.append(chunk);
        }
        check(assembler.isComplete(), "large frame not complete");
        check(Arrays.equals(assembler.payload(), big), "large frame payload mismatch");
    }

    private static void testFrameLimits() {
        try {
            BleFrames.encode(new byte[BleFrames.MAX_PAYLOAD + 1], 23);
            throw new AssertionError("encode accepted a payload over 1 MB");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            BleFrames.encode(new byte[1], 5);
            throw new AssertionError("encode accepted an MTU too small to carry payload");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void testAssemblerGuards() throws IOException {
        // Version > 1 is unsupported.
        BleFrames.Assembler version = new BleFrames.Assembler();
        expectIOException(version, new byte[] {2, 0, 0, 0, 1}, "unsupported version");

        // First chunk must carry the full 5-byte header.
        BleFrames.Assembler shortHeader = new BleFrames.Assembler();
        expectIOException(shortHeader, new byte[] {1, 0, 0, 0}, "short header");

        // Payload overflowing the declared length is rejected.
        BleFrames.Assembler overflow = new BleFrames.Assembler();
        expectIOException(overflow, new byte[] {1, 0, 0, 0, 1, 7, 7}, "overflow");

        // An incomplete frame has no payload yet.
        BleFrames.Assembler incomplete = new BleFrames.Assembler();
        incomplete.append(new byte[] {1, 0, 0, 0, 5, 7});
        check(!incomplete.isComplete(), "incomplete frame reported complete");
        check(incomplete.totalLength() == 5, "declared length should be 5");
        try {
            incomplete.payload();
            throw new AssertionError("payload() returned data for an incomplete frame");
        } catch (IllegalStateException expected) {
            // expected
        }
    }

    private static void testCredentials() {
        check("test".hashCode() == TEST_SSID_HASH,
                "String.hashCode(\"test\") changed: " + "test".hashCode());
        check(BleCredentialsCodec.ssidHashCode("test") == TEST_SSID_WIRE_HASH,
                "ssidHashCode(\"test\") " + BleCredentialsCodec.ssidHashCode("test")
                        + " != " + TEST_SSID_WIRE_HASH);

        // Wire type byte mapping (native parser 0x3954b1c): OPEN=0, WEP=1, WPA=2,
        // UNKNOWN=3, NONE=4. These are not the protobuf enum numbers.
        check(wireType(BleCredentialsCodec.WIFI_TYPE_OPEN) == 0, "wire type of OPEN");
        check(wireType(BleCredentialsCodec.WIFI_TYPE_WEP) == 1, "wire type of WEP");
        check(wireType(BleCredentialsCodec.WIFI_TYPE_WPA) == 2, "wire type of WPA");
        check(wireType(BleCredentialsCodec.WIFI_TYPE_UNKNOWN) == 3, "wire type of UNKNOWN");
        check(wireType(BleCredentialsCodec.WIFI_TYPE_NONE) == 4, "wire type of NONE");

        byte[] tlv = BleCredentialsCodec.encodeTlv(
                "test", "pw", BleCredentialsCodec.WIFI_TYPE_WPA, TEST_SSID_WIRE_HASH, "");
        check(hex(tlv).equals(EXPECTED_TLV_HEX),
                "tlv hex " + hex(tlv) + " != " + EXPECTED_TLV_HEX);

        // The journal-diagnostics accessor must expose exactly the bytes that are sent.
        byte[] logged = BleCredentialsCodec.tlvRecord(
                "test", "pw", "", BleCredentialsCodec.WIFI_TYPE_WPA);
        check(hex(logged).equals(EXPECTED_TLV_HEX),
                "tlvRecord hex " + hex(logged) + " != " + EXPECTED_TLV_HEX);

        // UNKNOWN wifi type carries a 2-byte little-endian ssid hash instead of the SSID.
        // "OpenStation".hashCode() == -426093718, signed remainder -24417 == 0xFFFFA09F,
        // low two bytes 9F A0 on the wire. Expected bytes computed independently.
        check("OpenStation".hashCode() == -426093718,
                "String.hashCode(\"OpenStation\") changed: " + "OpenStation".hashCode());
        check(BleCredentialsCodec.ssidHashCode("OpenStation") == -24417,
                "ssidHashCode(\"OpenStation\") "
                        + BleCredentialsCodec.ssidHashCode("OpenStation") + " != -24417");
        String negativeHex = "039fa002707700";
        byte[] negative = BleCredentialsCodec.encodeTlv(
                "OpenStation", "pw", BleCredentialsCodec.WIFI_TYPE_UNKNOWN, -24417, "");
        check(hex(negative).equals(negativeHex),
                "unknown-type tlv hex " + hex(negative) + " != " + negativeHex);

        // OPEN wifi type has no hash; empty password is a zero length; token "tok" trails.
        String openHex = "0001610000";
        byte[] open = BleCredentialsCodec.encodeTlv(
                "a", null, BleCredentialsCodec.WIFI_TYPE_OPEN, 97, "");
        check(hex(open).equals(openHex), "open tlv hex " + hex(open) + " != " + openHex);

        String tokenHex = "02047465737402707703746f6b";
        byte[] token = BleCredentialsCodec.encodeTlv(
                "test", "pw", BleCredentialsCodec.WIFI_TYPE_WPA, TEST_SSID_WIRE_HASH, "tok");
        check(hex(token).equals(tokenHex), "token tlv hex " + hex(token) + " != " + tokenHex);

        // NONE wifi type: only the x-token field is present.
        String noneHex = "0403746f6b";
        byte[] none = BleCredentialsCodec.encodeTlv(
                "", "", BleCredentialsCodec.WIFI_TYPE_NONE, 0, "tok");
        check(hex(none).equals(noneHex), "none tlv hex " + hex(none) + " != " + noneHex);
        // NONE does not need an SSID at all: a null one must not throw (the hash is
        // computed by the JSON/journal helpers even though it is unused here).
        check(hex(BleCredentialsCodec.tlvRecord(null, "", "tok",
                        BleCredentialsCodec.WIFI_TYPE_NONE)).equals(noneHex),
                "tlvRecord(null ssid, NONE) mismatch");

        // A non-UNKNOWN type must carry an SSID; over-255-byte fields are rejected.
        try {
            BleCredentialsCodec.encodeTlv("", "pw", BleCredentialsCodec.WIFI_TYPE_WPA, 0, "");
            throw new AssertionError("empty SSID accepted for WPA");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            BleCredentialsCodec.encodeTlv("x", new String(new char[256]).replace('\0', 'p'),
                    BleCredentialsCodec.WIFI_TYPE_WPA, 0, "");
            throw new AssertionError("256-byte password accepted");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void testPlaintextJson() {
        String json = BleCredentialsCodec.plaintextJson("test", "pw");
        check(json.equals(EXPECTED_PLAINTEXT_JSON),
                "plaintextJson " + json + " != " + EXPECTED_PLAINTEXT_JSON);
        check(!json.contains("\n") && !json.contains("\r"), "base64 must not be line-wrapped");

        String prefix = "{\"plaintext\":\"";
        String suffix = "\"}";
        check(json.startsWith(prefix) && json.endsWith(suffix), "plaintextJson envelope");
        String base64 = json.substring(prefix.length(), json.length() - suffix.length());
        byte[] decoded = Base64.getDecoder().decode(base64);
        byte[] expected = BleCredentialsCodec.encodeTlv(
                "test", "pw", BleCredentialsCodec.WIFI_TYPE_WPA, TEST_SSID_WIRE_HASH, "");
        check(Arrays.equals(decoded, expected), "base64 does not decode to the tlv bytes");

        byte[] bytes = BleCredentialsCodec.plaintextJsonBytes("test", "pw");
        check(Arrays.equals(bytes, json.getBytes(StandardCharsets.UTF_8)),
                "plaintextJsonBytes != plaintextJson UTF-8 bytes");

        // The official-app plaintext shape: UNKNOWN type + little-endian short hash, no
        // SSID. The station resolves that hash against its own scan list, so the two
        // shapes must stay distinct on the wire.
        String unknownJson = BleCredentialsCodec.plaintextJsonUnknown("test", "pw");
        check(unknownJson.startsWith(prefix) && unknownJson.endsWith(suffix),
                "unknown plaintextJson envelope");
        check(!unknownJson.equals(json), "unknown shape must differ from the WPA shape");

        // The production writer builds one record array and lets the envelope wrap that
        // same array; both shapes must reproduce the convenience overloads byte-for-byte,
        // so the journaled record can never drift from the bytes on the wire.
        byte[] wpaRecord = BleCredentialsCodec.tlvRecord(
                "test", "pw", "", BleCredentialsCodec.WIFI_TYPE_WPA);
        check(BleCredentialsCodec.plaintextJsonForRecord(wpaRecord).equals(json),
                "plaintextJsonForRecord(WPA) != plaintextJson");
        byte[] unknownRecord = BleCredentialsCodec.tlvRecord(
                "test", "pw", "", BleCredentialsCodec.WIFI_TYPE_UNKNOWN);
        check(BleCredentialsCodec.plaintextJsonForRecord(unknownRecord).equals(unknownJson),
                "plaintextJsonForRecord(UNKNOWN) != plaintextJsonUnknown");
        byte[] unknownDecoded = Base64.getDecoder().decode(
                unknownJson.substring(prefix.length(), unknownJson.length() - suffix.length()));
        byte[] unknownExpected = BleCredentialsCodec.encodeTlv(
                "test", "pw", BleCredentialsCodec.WIFI_TYPE_UNKNOWN, TEST_SSID_WIRE_HASH, "");
        check(Arrays.equals(unknownDecoded, unknownExpected),
                "unknown plaintextJson does not decode to the UNKNOWN tlv bytes");
        check(BleCredentialsCodec.plaintextJson("test", "pw", "",
                BleCredentialsCodec.WIFI_TYPE_UNKNOWN).equals(unknownJson),
                "explicit-type overload disagrees with plaintextJsonUnknown");

        // Negative hash (negative remainder) keeps its low 16 bits on the wire.
        String negativeUnknown = BleCredentialsCodec.plaintextJsonUnknown("OpenStation", "pw");
        byte[] negativeDecoded = Base64.getDecoder().decode(
                negativeUnknown.substring(prefix.length(),
                        negativeUnknown.length() - suffix.length()));
        check(hex(negativeDecoded).equals("039fa002707700"),
                "OpenStation unknown tlv " + hex(negativeDecoded)
                        + " != 039fa002707700");

        // The three-argument overload must carry x_token_code in the trailing field.
        String tokenJson = BleCredentialsCodec.plaintextJson("test", "pw", "tok");
        check(tokenJson.startsWith(prefix) && tokenJson.endsWith(suffix),
                "x-token plaintextJson envelope");
        byte[] tokenDecoded = Base64.getDecoder().decode(
                tokenJson.substring(prefix.length(), tokenJson.length() - suffix.length()));
        byte[] tokenExpected = BleCredentialsCodec.encodeTlv(
                "test", "pw", BleCredentialsCodec.WIFI_TYPE_WPA, TEST_SSID_WIRE_HASH, "tok");
        check(Arrays.equals(tokenDecoded, tokenExpected),
                "x-token plaintextJson does not carry x_token_code");
    }

    private static void testWifiListMentions() {
        byte[] list = ("[{\"ssid\":\"OpenStation\",\"signal\":-47,\"secure\":true},"
                + "{\"ssid\":\"Neighbour\",\"signal\":-80,\"secure\":true}]")
                .getBytes(StandardCharsets.UTF_8);
        check(StationWifiList.mentions(list, "OpenStation"),
                "mentions missed an exact SSID");
        check(!StationWifiList.mentions(list, "Open"),
                "mentions matched a prefix of another SSID");
        check(!StationWifiList.mentions(list, "OpenStation2"),
                "mentions matched a longer SSID");
        check(!StationWifiList.mentions(new byte[0], "OpenStation"),
                "mentions accepted an empty value");
        check(!StationWifiList.mentions(list, ""),
                "mentions accepted an empty SSID");
        check(!StationWifiList.mentions(null, "OpenStation"),
                "mentions accepted null");

        check(Boolean.TRUE.equals(StationWifiList.secure(list, "OpenStation")),
                "secure(OpenStation) should be true");
        check(Boolean.TRUE.equals(StationWifiList.secure(list, "Neighbour")),
                "secure(Neighbour) should be true");
        check(StationWifiList.secure(list, "Missing") == null,
                "secure(Missing) should be null");
        byte[] openList = ("[{\"ssid\":\"OpenStation\",\"signal\":-40,\"secure\":false}]")
                .getBytes(StandardCharsets.UTF_8);
        check(Boolean.FALSE.equals(StationWifiList.secure(openList, "OpenStation")),
                "secure(open) should be false");
        // The flag may precede the ssid in the object (HashMap order is not insertion).
        byte[] reordered = ("[{\"secure\":false,\"signal\":-40,\"ssid\":\"Re\"}]")
                .getBytes(StandardCharsets.UTF_8);
        check(Boolean.FALSE.equals(StationWifiList.secure(reordered, "Re")),
                "secure must be read from the enclosing object regardless of key order");

        // AUTO shape choice: hash path only for a visible AP the station does not mark open.
        check(StationWifiList.preferHashPath(true, Boolean.TRUE), "preferHashPath(true,true)");
        check(StationWifiList.preferHashPath(true, null),
                "preferHashPath(true,null) should still take the official path");
        check(!StationWifiList.preferHashPath(true, Boolean.FALSE),
                "preferHashPath(true,false): an OPEN scan entry cannot join a WPA2 AP");
        check(!StationWifiList.preferHashPath(false, Boolean.TRUE),
                "preferHashPath(false,…) must use the typed record");
        check(!StationWifiList.preferHashPath(false, null), "preferHashPath(false,null)");

        // Gson escapes apostrophes/quotes/backslashes inside values; structural parsing must
        // still match them, and a key-named SSID must not match the key itself.
        byte[] escaped = ("[{\"ssid\":\"Bob's Wi-Fi\",\"signal\":-50,\"secure\":true},"
                + "{\"ssid\":\"a\\\"b\\\\c\",\"signal\":-60,\"secure\":false}]")
                .getBytes(StandardCharsets.UTF_8);
        check(StationWifiList.mentions(escaped, "Bob's Wi-Fi"), "escaped apostrophe SSID");
        check(Boolean.TRUE.equals(StationWifiList.secure(escaped, "Bob's Wi-Fi")),
                "escaped apostrophe secure flag");
        check(StationWifiList.mentions(escaped, "a\"b\\c"), "escaped quote/backslash SSID");
        check(Boolean.FALSE.equals(StationWifiList.secure(escaped, "a\"b\\c")),
                "escaped quote/backslash secure flag");
        byte[] batch = "[{\"ssid\":\"OpenStation\",\"secure\":true}]".getBytes(StandardCharsets.UTF_8);
        check(!StationWifiList.mentions(batch, "ssid"), "SSID named like the JSON key");
        check(!StationWifiList.mentions(batch, "secure"), "SSID named like the JSON key");
        check(!StationWifiList.mentions("[{\"ssid\":\"OpenSta".getBytes(StandardCharsets.UTF_8),
                "OpenSta"), "incomplete JSON entry must not match");
    }

    private static void testWifiListAssembly() {
        // Mirror the hardware read of 10:23: a 512-byte prefix followed by a 33-byte tail,
        // with the target SSID in the tail half of the list.
        StringBuilder sb = new StringBuilder("[{\"secure\":true,\"ssid\":\"");
        for (int i = 0; i < 470; i++) {
            sb.append('A');
        }
        sb.append("\",\"signal\":-30},{\"secure\":true,\"ssid\":\"OpenStation\",")
                .append("\"signal\":-22},{\"secure\":true,\"ssid\":\"ASUS_88\",\"signal\":-89}]");
        byte[] whole = sb.toString().getBytes(StandardCharsets.UTF_8);
        check(whole.length > 512 && whole.length < 700, "fixture size " + whole.length);
        byte[] prefix = Arrays.copyOfRange(whole, 0, 512);
        byte[] tail = Arrays.copyOfRange(whole, 512, whole.length);
        WifiListAssembler assembler = new WifiListAssembler();
        check(assembler.append(prefix) == null, "prefix alone must not complete the list");
        check(assembler.size() == 512, "prefix accumulated " + assembler.size());
        byte[] assembled = assembler.append(tail);
        check(assembled != null && Arrays.equals(whole, assembled),
                "split list did not reassemble byte-for-byte");
        check(StationWifiList.mentions(assembled, "OpenStation"),
                "SSID in the tail half was lost after reassembly");
        check(Boolean.TRUE.equals(StationWifiList.secure(assembled, "OpenStation")),
                "secure flag in the tail half was lost after reassembly");
        check(assembler.size() == 0, "buffer must reset after a complete list");

        // A fresh list start replaces a partial buffer (a poll that restarted from byte 0).
        check(assembler.append(prefix) == null, "partial prefix accepted");
        byte[] fresh = "[{\"ssid\":\"Fresh\",\"secure\":false}]".getBytes(StandardCharsets.UTF_8);
        byte[] freshDone = assembler.append(fresh);
        check(freshDone != null && Arrays.equals(fresh, freshDone),
                "new list start must reset the partial buffer");

        // A single complete read works immediately; empty/null chunks are ignored.
        check(assembler.append(null) == null && assembler.append(new byte[0]) == null,
                "null/empty chunks must not complete");
        byte[] single = assembler.append(fresh);
        check(single != null && Arrays.equals(fresh, single), "single complete chunk");

        // An oversized partial payload is dropped rather than accumulated forever.
        byte[] huge = new byte[WifiListAssembler.CAP_BYTES + 1];
        Arrays.fill(huge, (byte) 'x');
        check(assembler.append(huge) == null, "oversized chunk must not complete");
        check(assembler.size() == 0, "oversized chunk must reset the buffer");
        byte[] afterHuge = assembler.append(fresh);
        check(afterHuge != null && Arrays.equals(fresh, afterHuge),
                "assembler must recover after an oversized chunk");
    }

    private static void testStatus() {
        check(SetupStatus.parse("{\"status\":101}") == 101, "parse 101");
        check(SetupStatus.parse("{ \"status\" : 3 }") == 3, "parse 3 with whitespace");
        check(SetupStatus.parse("{\"status\":0}") == 0, "parse 0");
        check(SetupStatus.parse("{\"status\":109}") == 109, "parse 109");
        check(SetupStatus.parse(null) == -1, "parse null");
        check(SetupStatus.parse("") == -1, "parse empty");
        check(SetupStatus.parse("{}") == -1, "parse missing key");
        check(SetupStatus.parse("{\"status\":}") == -1, "parse missing value");
        check(SetupStatus.parse("{\"status\":\"101\"}") == -1, "parse quoted value");
        check(SetupStatus.parse("garbage") == -1, "parse garbage");
        check(SetupStatus.parse("{\"msg\":\"status\",\"status\":101}") == 101,
                "value equal to the key name must be skipped");
        check(SetupStatus.parse("{\"error\":{\"status\":3},\"status\":101}") == 101,
                "nested status must not shadow the top-level one");
        check(SetupStatus.parse("{\"status\":101abc}") == -1, "trailing garbage");
        check(SetupStatus.parse("{\"status\":101.5}") == -1, "fractional value");

        check("NETWORK_CONNECT_OK".equals(SetupStatus.name(101)), "name 101");
        check("OK".equals(SetupStatus.name(109)), "name 109");
        check("UNKNOWN(999)".equals(SetupStatus.name(999)), "name 999");

        check(SetupStatus.isError(SetupStatus.SOMETHING_WENT_WRONG), "isError 1");
        check(SetupStatus.isError(SetupStatus.WRONG_WIFI_PASSWORD), "isError 3");
        check(SetupStatus.isError(SetupStatus.GENERIC_BLE_ERROR), "isError 7");
        check(!SetupStatus.isError(SetupStatus.NONE), "isError 0");
        check(!SetupStatus.isError(SetupStatus.STARTED), "isError 100");
        check(!SetupStatus.isError(SetupStatus.NETWORK_CONNECT_OK), "isError 101");

        check(SetupStatus.isTerminalSuccess(SetupStatus.NETWORK_CONNECT_OK), "terminal 101");
        check(SetupStatus.isTerminalSuccess(SetupStatus.BACKEND_REGISTER_OK), "terminal 102");
        check(SetupStatus.isTerminalSuccess(SetupStatus.CONFIGURATION_FINISHED), "terminal 108");
        check(SetupStatus.isTerminalSuccess(SetupStatus.OK), "terminal 109");
        check(!SetupStatus.isTerminalSuccess(SetupStatus.UPDATE_DOWNLOAD_START), "terminal 103");
        check(!SetupStatus.isTerminalSuccess(SetupStatus.CANNOT_CONNECT_TO_THE_WIFI), "terminal 2");
    }

    private static byte[] makePayload(int size) {
        byte[] payload = new byte[size];
        for (int i = 0; i < size; i++) {
            payload[i] = (byte) (i * 31 + 7);
        }
        return payload;
    }

    private static void expectIOException(BleFrames.Assembler assembler, byte[] chunk, String what) {
        try {
            assembler.append(chunk);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError(what + ": expected IOException");
    }

    /** First TLV byte produced for the given wire type constant. */
    private static int wireType(int wifiType) {
        return BleCredentialsCodec.encodeTlv("t", "", wifiType, 0, "")[0] & 0xFF;
    }

    private static String hex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(digits[(b >> 4) & 0x0F]);
            sb.append(digits[b & 0x0F]);
        }
        return sb.toString();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
