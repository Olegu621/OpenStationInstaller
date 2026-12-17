package dev.openstation.installer.net;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * DNS wire-format codec for {@link LocalDnsServer}: reads the first question of a query and
 * builds the small answers the hijacking resolver needs.
 *
 * <p>Pure Java on purpose (no Android imports) so the codec can be unit-tested on a desktop JVM.
 * Compression pointers are rejected in the question section; queries never use them.</p>
 */
public final class DnsWire {

    /** A record type (QTYPE 1). */
    public static final int TYPE_A = 1;
    /** AAAA record type (QTYPE 28). */
    public static final int TYPE_AAAA = 28;
    /** Internet class (QCLASS 1). */
    public static final int CLASS_IN = 1;
    /** RCODE 0: no error. */
    public static final int RCODE_NOERROR = 0;
    /** RCODE 1: format error. */
    public static final int RCODE_FORMERR = 1;
    /** RCODE 2: server failure. */
    public static final int RCODE_SERVFAIL = 2;

    private static final int HEADER_SIZE = 12;
    private static final int MAX_PRESENTATION_NAME = 253;
    private static final int ANSWER_TTL_SECONDS = 60;

    private static final int FLAG_QR = 0x8000;
    private static final int FLAG_OPCODE = 0x7800;
    private static final int FLAG_AA = 0x0400;
    private static final int FLAG_TC = 0x0200;
    private static final int FLAG_RD = 0x0100;
    private static final int FLAG_RA = 0x0080;
    private static final int FLAG_RCODE = 0x000F;

    private DnsWire() {
    }

    /** First question of a DNS query. */
    public static final class Question {
        /** Presentation-form name as sent on the wire, no trailing root dot. */
        public final String name;
        /** QTYPE, unsigned. */
        public final int type;
        /** QCLASS, unsigned. */
        public final int qclass;

        public Question(String name, int type, int qclass) {
            this.name = name;
            this.type = type;
            this.qclass = qclass;
        }

        @Override
        public String toString() {
            return name + " type=" + type + " class=" + qclass;
        }
    }

    /** Parsed pieces of a query that the response builders need. */
    private static final class Parsed {
        final Question question;   // null when QDCOUNT is 0
        final int id;
        final int flags;
        final int endOffset;       // offset just past QTYPE/QCLASS

        Parsed(Question question, int id, int flags, int endOffset) {
            this.question = question;
            this.id = id;
            this.flags = flags;
            this.endOffset = endOffset;
        }
    }

    /**
     * Parses the first question of a DNS query.
     *
     * @throws IOException if the message is too short, the question is truncated, or the
     *                     question name uses a compression pointer
     */
    public static Question question(byte[] msg) throws IOException {
        Parsed parsed = parse(msg);
        if (parsed.question == null) {
            throw new IOException("dns query has no question");
        }
        return parsed.question;
    }

    /**
     * Builds a response carrying one A record for the query's first question.
     *
     * <p>QR=1, RD copied from the query, RA=1, AA=1, RCODE=0, TTL 60; the question is echoed
     * byte for byte.</p>
     */
    public static byte[] answerA(byte[] query, String ipv4) throws IOException {
        Parsed parsed = parse(query);
        if (parsed.question == null) {
            throw new IOException("dns query has no question");
        }
        byte[] address = parseIpv4(ipv4);
        ByteArrayOutputStream out = new ByteArrayOutputStream(parsed.endOffset + 16);
        writeHeader(out, parsed.id, parsed.flags, 1, 1, RCODE_NOERROR, true);
        out.write(query, HEADER_SIZE, parsed.endOffset - HEADER_SIZE);
        writeU16(out, 0xC00C);               // answer name: pointer to the question name
        writeU16(out, TYPE_A);
        writeU16(out, CLASS_IN);
        writeU32(out, ANSWER_TTL_SECONDS);
        writeU16(out, address.length);
        out.write(address, 0, address.length);
        return out.toByteArray();
    }

    /**
     * Builds a response with no answer records (NODATA), echoing the question and the given RCODE.
     */
    public static byte[] answerEmpty(byte[] query, int rcode) throws IOException {
        Parsed parsed = parse(query);
        int qdcount = parsed.question == null ? 0 : 1;
        ByteArrayOutputStream out = new ByteArrayOutputStream(parsed.endOffset);
        writeHeader(out, parsed.id, parsed.flags, qdcount, 0, rcode, true);
        if (qdcount == 1) {
            out.write(query, HEADER_SIZE, parsed.endOffset - HEADER_SIZE);
        }
        return out.toByteArray();
    }

    /**
     * Builds a SERVFAIL response for any input, including malformed messages. Never throws.
     *
     * <p>When the question can be parsed it is echoed; otherwise only a bare header is returned.</p>
     */
    public static byte[] servfail(byte[] query) {
        return errorResponse(query, RCODE_SERVFAIL);
    }

    /** Builds a FORMERR response for any input, including malformed messages. Never throws. */
    public static byte[] formerr(byte[] query) {
        return errorResponse(query, RCODE_FORMERR);
    }

    private static byte[] errorResponse(byte[] query, int rcode) {
        int id = 0;
        int flags = 0;
        int qdcount = 0;
        int endOffset = HEADER_SIZE;
        if (query != null && query.length >= 2) {
            id = u16(query, 0);
        }
        if (query != null && query.length >= HEADER_SIZE) {
            flags = u16(query, 2);
            try {
                Parsed parsed = parse(query);
                if (parsed.question != null) {
                    qdcount = 1;
                    endOffset = parsed.endOffset;
                }
            } catch (IOException ignored) {
                qdcount = 0;
                endOffset = HEADER_SIZE;
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(endOffset);
        writeHeader(out, id, flags, qdcount, 0, rcode, false);
        if (qdcount == 1) {
            out.write(query, HEADER_SIZE, endOffset - HEADER_SIZE);
        }
        return out.toByteArray();
    }

    /**
     * Returns a TC=1 copy of a response for a UDP client: the header plus the question only,
     * with AN/NS/AR counts zeroed, so the client retries the query over TCP. When the message
     * is already within {@code maxLength} it is returned unchanged.
     */
    public static byte[] truncate(byte[] msg, int maxLength) {
        if (msg == null || msg.length <= maxLength) {
            return msg;
        }
        int id = msg.length >= 2 ? u16(msg, 0) : 0;
        int flags = msg.length >= HEADER_SIZE ? u16(msg, 2) : 0;
        byte[] question = null;
        if (msg.length >= HEADER_SIZE) {
            try {
                Parsed parsed = parse(msg);
                if (parsed.question != null) {
                    question = new byte[parsed.endOffset - HEADER_SIZE];
                    System.arraycopy(msg, HEADER_SIZE, question, 0, question.length);
                }
            } catch (IOException ignored) {
                // Header-only truncated answer still carries TC and the original ID.
            }
        }
        int length = HEADER_SIZE + (question == null ? 0 : question.length);
        boolean withQuestion = question != null && length <= maxLength;
        ByteArrayOutputStream out = new ByteArrayOutputStream(withQuestion ? length : HEADER_SIZE);
        writeU16(out, id);
        writeU16(out, (flags | FLAG_QR | FLAG_TC) & 0xFFFF);
        writeU16(out, withQuestion ? 1 : 0);
        writeU16(out, 0);
        writeU16(out, 0);
        writeU16(out, 0);
        if (withQuestion) {
            out.write(question, 0, question.length);
        }
        return out.toByteArray();
    }

    /** True when the QR bit is set (the message is a response, not a query). */
    public static boolean isResponse(byte[] msg) {
        return msg != null && msg.length >= HEADER_SIZE && (msg[2] & 0x80) != 0;
    }

    /** RCODE of a message, or -1 when it is shorter than a header. */
    public static int responseCode(byte[] msg) {
        return msg != null && msg.length >= HEADER_SIZE ? u16(msg, 2) & FLAG_RCODE : -1;
    }

    /** ANCOUNT of a message, or -1 when it is shorter than a header. */
    public static int answerCount(byte[] msg) {
        return msg != null && msg.length >= HEADER_SIZE ? u16(msg, 6) : -1;
    }

    /**
     * IPv4 addresses from the answer section of a DNS response, in message order.
     * Questions and non-A answers are skipped. Used by the Shizuku tunnel probe.
     */
    public static List<String> ipv4Answers(byte[] msg) throws IOException {
        if (msg == null || msg.length < HEADER_SIZE) {
            throw new IOException("dns message too short");
        }
        int questions = u16(msg, 4);
        int answers = u16(msg, 6);
        int offset = HEADER_SIZE;
        for (int i = 0; i < questions; i++) {
            offset = skipName(msg, offset);
            if (offset + 4 > msg.length) {
                throw new IOException("truncated question");
            }
            offset += 4;
        }
        List<String> addresses = new ArrayList<>();
        for (int i = 0; i < answers; i++) {
            offset = skipName(msg, offset);
            if (offset + 10 > msg.length) {
                throw new IOException("truncated answer");
            }
            int type = u16(msg, offset);
            int rdLength = u16(msg, offset + 8);
            offset += 10;
            if (offset + rdLength > msg.length) {
                throw new IOException("truncated rdata");
            }
            if (type == TYPE_A && rdLength == 4) {
                addresses.add((msg[offset] & 0xFF) + "." + (msg[offset + 1] & 0xFF)
                        + "." + (msg[offset + 2] & 0xFF) + "." + (msg[offset + 3] & 0xFF));
            }
            offset += rdLength;
        }
        return addresses;
    }

    private static int skipName(byte[] msg, int offset) throws IOException {
        while (true) {
            if (offset >= msg.length) {
                throw new IOException("truncated name");
            }
            int length = msg[offset] & 0xFF;
            if (length == 0) {
                return offset + 1;
            }
            if ((length & 0xC0) == 0xC0) {
                if (offset + 2 > msg.length) {
                    throw new IOException("truncated compression pointer");
                }
                return offset + 2;
            }
            if ((length & 0xC0) != 0) {
                throw new IOException("bad label length");
            }
            offset += 1 + length;
        }
    }

    /** Transaction ID, unsigned; -1 when the message is shorter than two bytes. */
    public static int id(byte[] msg) {
        if (msg == null || msg.length < 2) {
            return -1;
        }
        return u16(msg, 0);
    }

    /**
     * Parses a dotted-quad IPv4 literal.
     *
     * @throws IOException if the string is not a valid IPv4 address
     */
    static byte[] parseIpv4(String ipv4) throws IOException {
        if (ipv4 == null) {
            throw new IOException("ipv4 is null");
        }
        String[] parts = ipv4.trim().split("\\.", -1);
        if (parts.length != 4) {
            throw new IOException("not an IPv4 literal: " + ipv4);
        }
        byte[] address = new byte[4];
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                throw new IOException("not an IPv4 literal: " + ipv4);
            }
            int value = 0;
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                if (c < '0' || c > '9') {
                    throw new IOException("not an IPv4 literal: " + ipv4);
                }
                value = value * 10 + (c - '0');
            }
            if (value > 255) {
                throw new IOException("not an IPv4 literal: " + ipv4);
            }
            address[i] = (byte) value;
        }
        return address;
    }

    private static Parsed parse(byte[] msg) throws IOException {
        if (msg == null) {
            throw new IOException("null dns message");
        }
        if (msg.length < HEADER_SIZE) {
            throw new IOException("dns message too short: " + msg.length + " bytes");
        }
        int id = u16(msg, 0);
        int flags = u16(msg, 2);
        int qdcount = u16(msg, 4);
        if (qdcount == 0) {
            return new Parsed(null, id, flags, HEADER_SIZE);
        }
        StringBuilder name = new StringBuilder(32);
        int offset = HEADER_SIZE;
        while (true) {
            if (offset >= msg.length) {
                throw new IOException("truncated question name");
            }
            int labelLength = msg[offset++] & 0xFF;
            if (labelLength == 0) {
                break;
            }
            if ((labelLength & 0xC0) != 0) {
                throw new IOException("compression pointer in question name");
            }
            if (offset + labelLength > msg.length) {
                throw new IOException("truncated label in question name");
            }
            if (name.length() > 0) {
                name.append('.');
            }
            if (name.length() + labelLength > MAX_PRESENTATION_NAME) {
                throw new IOException("question name too long");
            }
            name.append(new String(msg, offset, labelLength, StandardCharsets.ISO_8859_1));
            offset += labelLength;
        }
        if (offset + 4 > msg.length) {
            throw new IOException("truncated question type/class");
        }
        int type = u16(msg, offset);
        offset += 2;
        int qclass = u16(msg, offset);
        offset += 2;
        return new Parsed(new Question(name.toString(), type, qclass), id, flags, offset);
    }

    private static void writeHeader(ByteArrayOutputStream out, int id, int queryFlags,
                                    int qdcount, int ancount, int rcode, boolean authoritative) {
        int flags = FLAG_QR | (queryFlags & (FLAG_OPCODE | FLAG_RD)) | FLAG_RA
                | (rcode & FLAG_RCODE);
        if (authoritative) {
            flags |= FLAG_AA;
        }
        writeU16(out, id);
        writeU16(out, flags);
        writeU16(out, qdcount);
        writeU16(out, ancount);
        writeU16(out, 0);
        writeU16(out, 0);
    }

    /** Big-endian unsigned 16-bit read; the caller has already checked the bounds. */
    public static int u16(byte[] msg, int offset) {
        return ((msg[offset] & 0xFF) << 8) | (msg[offset + 1] & 0xFF);
    }

    private static void writeU16(ByteArrayOutputStream out, int value) {
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream out, long value) {
        out.write((int) (value >>> 24) & 0xFF);
        out.write((int) (value >>> 16) & 0xFF);
        out.write((int) (value >>> 8) & 0xFF);
        out.write((int) value & 0xFF);
    }
}
