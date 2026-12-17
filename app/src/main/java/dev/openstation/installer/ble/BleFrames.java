package dev.openstation.installer.ble;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Framing for the station's BLE provisioning GATT service.
 *
 * <p>Every write request and every read response is framed as
 * {@code [version:u8=1][totalLen:i32 big-endian][payload bytes]}. The first packet of a
 * message carries the 5-byte header; subsequent packets are raw payload bytes.
 *
 * <p>Write chunk sizes: {@code mtu-5} for the first chunk and {@code min(mtu-5, 2048)} for
 * later chunks. Read responses are capped server-side at {@code mtu-1} per packet; the
 * client only has to reassemble, appending chunks until the accumulated payload reaches
 * {@code totalLen}.
 *
 * <p>Pure Java, no Android dependencies.
 */
public final class BleFrames {

    /** Framing version emitted by {@link #encode}. Versions above this are unsupported. */
    public static final int VERSION = 1;

    /** Hard cap on a framed payload; also bounds the length the assembler will accept. */
    public static final int MAX_PAYLOAD = 1024 * 1024;

    private static final int HEADER_LENGTH = 5;
    private static final int MAX_LATER_CHUNK = 2048;

    private BleFrames() {
    }

    /**
     * Splits {@code payload} into GATT write chunks, each prefixed/framed as the protocol
     * requires. The returned list always has at least one element: for an empty payload
     * the single chunk is just the 5-byte header.
     *
     * @throws IllegalArgumentException if {@code payload} is null, longer than
     *         {@link #MAX_PAYLOAD} (1 MB), or {@code mtu} is too small to carry a chunk
     */
    public static List<byte[]> encode(byte[] payload, int mtu) {
        if (payload == null) {
            throw new IllegalArgumentException("payload == null");
        }
        if (payload.length > MAX_PAYLOAD) {
            throw new IllegalArgumentException(
                    "payload too large: " + payload.length + " > " + MAX_PAYLOAD + " bytes");
        }
        if (mtu < HEADER_LENGTH) {
            throw new IllegalArgumentException(
                    "mtu too small for the 5-byte frame header: " + mtu);
        }
        int firstCapacity = mtu - HEADER_LENGTH;
        if (payload.length > 0 && firstCapacity == 0) {
            throw new IllegalArgumentException(
                    "mtu too small to carry any payload: " + mtu);
        }

        List<byte[]> chunks = new ArrayList<byte[]>();
        int total = payload.length;

        int firstLength = Math.min(total, firstCapacity);
        byte[] first = new byte[HEADER_LENGTH + firstLength];
        first[0] = (byte) VERSION;
        first[1] = (byte) (total >>> 24);
        first[2] = (byte) (total >>> 16);
        first[3] = (byte) (total >>> 8);
        first[4] = (byte) total;
        System.arraycopy(payload, 0, first, HEADER_LENGTH, firstLength);
        chunks.add(first);

        int offset = firstLength;
        int laterCapacity = Math.min(mtu - HEADER_LENGTH, MAX_LATER_CHUNK);
        while (offset < total) {
            int length = Math.min(laterCapacity, total - offset);
            byte[] chunk = new byte[length];
            System.arraycopy(payload, offset, chunk, 0, length);
            chunks.add(chunk);
            offset += length;
        }
        return chunks;
    }

    /**
     * Reassembles framed chunks (read responses) back into the original payload.
     * Feed each GATT read response to {@link #append} in order and stop when
     * {@link #isComplete()} returns true.
     */
    public static final class Assembler {

        private int version = -1;
        private int totalLength = -1;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private boolean complete;

        /**
         * Appends one GATT packet: the first packet must carry the 5-byte header, later
         * packets are raw payload.
         *
         * @throws IOException if the chunk is malformed, the framing version is
         *         unsupported, the declared length is invalid, or the accumulated payload
         *         would overflow the declared length
         */
        public void append(byte[] chunk) throws IOException {
            if (chunk == null) {
                throw new IOException("frame chunk == null");
            }
            if (complete) {
                throw new IOException("frame already complete (" + totalLength + " bytes)");
            }

            int payloadOffset;
            if (version < 0) {
                if (chunk.length < HEADER_LENGTH) {
                    throw new IOException(
                            "first chunk shorter than the 5-byte header: " + chunk.length);
                }
                int chunkVersion = chunk[0] & 0xFF;
                if (chunkVersion > VERSION) {
                    throw new IOException(
                            "unsupported frame version " + chunkVersion + " (max " + VERSION + ")");
                }
                int declared = ((chunk[1] & 0xFF) << 24)
                        | ((chunk[2] & 0xFF) << 16)
                        | ((chunk[3] & 0xFF) << 8)
                        | (chunk[4] & 0xFF);
                if (declared < 0 || declared > MAX_PAYLOAD) {
                    throw new IOException("invalid frame length: " + declared);
                }
                version = chunkVersion;
                totalLength = declared;
                payloadOffset = HEADER_LENGTH;
            } else {
                payloadOffset = 0;
            }

            int incoming = chunk.length - payloadOffset;
            if (buffer.size() + incoming > totalLength) {
                throw new IOException("frame overflow: " + (buffer.size() + incoming)
                        + " > " + totalLength + " bytes");
            }
            if (incoming > 0) {
                buffer.write(chunk, payloadOffset, incoming);
            }
            complete = buffer.size() == totalLength;
        }

        /** True once the accumulated payload equals the declared total length. */
        public boolean isComplete() {
            return complete;
        }

        /**
         * Returns the reassembled payload.
         *
         * @throws IllegalStateException if the frame is not complete yet
         */
        public byte[] payload() {
            if (!complete) {
                throw new IllegalStateException(
                        "frame incomplete: " + buffer.size() + " of " + totalLength + " bytes");
            }
            return buffer.toByteArray();
        }

        /** Declared payload length from the frame header, or -1 before the first append. */
        public int totalLength() {
            return totalLength;
        }
    }
}
