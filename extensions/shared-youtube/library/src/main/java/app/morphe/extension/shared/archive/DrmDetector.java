package app.morphe.extension.shared.archive;

/**
 * Detects DRM-encrypted MP4 (CENC/CBCS) or WebM (Matroska ContentEncryption) init segments
 * without heap allocations, so paid/DRM audio streams are never archived.
 */
public final class DrmDetector {
    // MP4 box FourCCs indicating encrypted sample entries or protection schemes.
    private static final int BOX_MOOV = fourCC('m', 'o', 'o', 'v');
    private static final int BOX_TRAK = fourCC('t', 'r', 'a', 'k');
    private static final int BOX_MDIA = fourCC('m', 'd', 'i', 'a');
    private static final int BOX_MINF = fourCC('m', 'i', 'n', 'f');
    private static final int BOX_STBL = fourCC('s', 't', 'b', 'l');
    private static final int BOX_STSD = fourCC('s', 't', 's', 'd');
    private static final int BOX_MP4A = fourCC('m', 'p', '4', 'a');
    private static final int BOX_AC3 = fourCC('a', 'c', '-', '3');
    private static final int BOX_EC3 = fourCC('e', 'c', '-', '3');
    private static final int BOX_OPUS = fourCC('O', 'p', 'u', 's');
    private static final int BOX_FLAC = fourCC('f', 'L', 'a', 'C');
    private static final int BOX_ENCA = fourCC('e', 'n', 'c', 'a');
    private static final int BOX_ENCV = fourCC('e', 'n', 'c', 'v');
    private static final int BOX_SINF = fourCC('s', 'i', 'n', 'f');
    private static final int BOX_PSSH = fourCC('p', 's', 's', 'h');

    // EBML / Matroska element IDs (with leading VINT marker bits intact).
    private static final long EBML_SEGMENT = 0x18538067L;
    private static final long EBML_TRACKS = 0x1654AE6BL;
    private static final long EBML_TRACK_ENTRY = 0xAEL;
    private static final long EBML_CONTENT_ENCODINGS = 0x6D80L;
    private static final long EBML_CONTENT_ENCODING = 0x6240L;
    private static final long EBML_CONTENT_ENCRYPTION = 0x5035L;
    private static final long EBML_CLUSTER = 0x1F43B675L;

    private static final int MAX_DEPTH = 10;

    private DrmDetector() {
    }

    public static boolean isEncryptedInitSegment(byte[] data, int offset, int length, String container) {
        if (data == null || length < 8 || offset < 0 || offset + length > data.length) {
            return false;
        }
        if (AudioItags.CONTAINER_M4A.equals(container)) {
            return scanMp4Boxes(data, offset, offset + length, 0);
        }
        if (AudioItags.CONTAINER_WEBM.equals(container)) {
            return scanEbml(data, offset, offset + length, 0);
        }
        return false;
    }

    private static boolean scanMp4Boxes(byte[] data, int start, int end, int depth) {
        if (depth > MAX_DEPTH) return false;
        int pos = start;
        while (pos + 8 <= end) {
            long size = readUint32(data, pos);
            int type = readInt32(data, pos + 4);
            int headerSize = 8;
            if (size == 1) {
                if (pos + 16 > end) return false;
                size = readInt64(data, pos + 8);
                headerSize = 16;
            } else if (size == 0) {
                size = end - pos;
            }
            if (size < headerSize) {
                return false;
            }
            if (type == BOX_ENCA || type == BOX_ENCV || type == BOX_SINF || type == BOX_PSSH) {
                return true;
            }
            boolean truncated = size > (end - pos);
            int boxEnd = truncated ? end : pos + (int) size;
            int childStart = pos + headerSize;
            if (type == BOX_MOOV || type == BOX_TRAK || type == BOX_MDIA || type == BOX_MINF || type == BOX_STBL) {
                if (scanMp4Boxes(data, childStart, boxEnd, depth + 1)) {
                    return true;
                }
            } else if (type == BOX_STSD) {
                // FullBox (4 bytes version/flags) + entry_count (4 bytes).
                if (childStart + 8 <= boxEnd && scanMp4Boxes(data, childStart + 8, boxEnd, depth + 1)) {
                    return true;
                }
            } else if (type == BOX_MP4A || type == BOX_AC3 || type == BOX_EC3
                    || type == BOX_OPUS || type == BOX_FLAC) {
                // AudioSampleEntry fixed header is 28 bytes before nested child boxes (esds, sinf, etc.).
                if (childStart + 28 <= boxEnd && scanMp4Boxes(data, childStart + 28, boxEnd, depth + 1)) {
                    return true;
                }
            }
            if (truncated) {
                return false;
            }
            pos = boxEnd;
        }
        return false;
    }

    private static boolean scanEbml(byte[] data, int start, int end, int depth) {
        if (depth > MAX_DEPTH) return false;
        int pos = start;
        while (pos < end) {
            int idLen = vintLength(data[pos] & 0xFF);
            if (idLen <= 0 || idLen > 4 || pos + idLen > end) return false;
            long id = 0;
            for (int i = 0; i < idLen; i++) {
                id = (id << 8) | (data[pos + i] & 0xFF);
            }
            pos += idLen;
            if (pos >= end) return false;

            int sizeLen = vintLength(data[pos] & 0xFF);
            if (sizeLen <= 0 || sizeLen > 8 || pos + sizeLen > end) return false;
            int firstMask = (1 << (8 - sizeLen)) - 1;
            long payloadSize = data[pos] & firstMask;
            boolean allOnes = (payloadSize == firstMask);
            for (int i = 1; i < sizeLen; i++) {
                int b = data[pos + i] & 0xFF;
                if (b != 0xFF) allOnes = false;
                payloadSize = (payloadSize << 8) | b;
            }
            pos += sizeLen;

            // Only ContentEncryption (0x5035) indicates DRM; ContentCompression (0x5034) is benign.
            if (id == EBML_CONTENT_ENCRYPTION) {
                return true;
            }
            // Stop at the first Cluster — tracks metadata precedes clusters.
            if (id == EBML_CLUSTER) {
                return false;
            }

            // Unknown-size or truncated master element: descend into remaining buffer.
            int elemEnd = allOnes ? end : (payloadSize > end - pos ? end : pos + (int) payloadSize);
            if (id == EBML_SEGMENT || id == EBML_TRACKS || id == EBML_TRACK_ENTRY
                    || id == EBML_CONTENT_ENCODINGS || id == EBML_CONTENT_ENCODING) {
                if (scanEbml(data, pos, elemEnd, depth + 1)) {
                    return true;
                }
            }
            if (allOnes || payloadSize > end - pos) {
                return false;
            }
            pos = elemEnd;
        }
        return false;
    }

    private static int vintLength(int firstByte) {
        if (firstByte == 0) return -1;
        int len = 1;
        int mask = 0x80;
        while ((firstByte & mask) == 0 && len < 8) {
            mask >>= 1;
            len++;
        }
        return (firstByte & mask) != 0 ? len : -1;
    }

    private static int fourCC(char a, char b, char c, char d) {
        return ((a & 0xFF) << 24) | ((b & 0xFF) << 16) | ((c & 0xFF) << 8) | (d & 0xFF);
    }

    private static int readInt32(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static long readUint32(byte[] b, int off) {
        return readInt32(b, off) & 0xFFFFFFFFL;
    }

    private static long readInt64(byte[] b, int off) {
        return ((long) readInt32(b, off) << 32) | readUint32(b, off + 4);
    }
}
