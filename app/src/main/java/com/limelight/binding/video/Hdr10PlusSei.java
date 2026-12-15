package com.limelight.binding.video;

import java.util.Arrays;

/**
 * Finds the HDR10+ dynamic metadata (SMPTE ST 2094-40) a frame carries: an ITU-T T.35 user data SEI
 * message in HEVC, a T.35 metadata OBU in AV1. The result is the T.35 payload from the country code
 * on, the form MediaCodec.PARAMETER_KEY_HDR10_PLUS_INFO takes.
 */
final class Hdr10PlusSei {
    private static final int T35_COUNTRY_US = 0xB5;
    private static final int T35_PROVIDER_SAMSUNG = 0x003C;
    private static final int T35_ORIENTED_CODE = 0x0001;
    private static final int T35_APPLICATION_ID = 4;
    private static final int T35_HEADER_LENGTH = 6;

    private static final int HEVC_NAL_PREFIX_SEI = 39;
    private static final int HEVC_NAL_SUFFIX_SEI = 40;
    private static final int SEI_USER_DATA_REGISTERED_T35 = 4;

    private static final int AV1_OBU_METADATA = 5;
    private static final int AV1_METADATA_ITUT_T35 = 4;

    private Hdr10PlusSei() {}

    /** The HDR10+ T.35 payload of an Annex B HEVC access unit, or null when it has none. */
    static byte[] hevc(byte[] data, int length) {
        int i = 0;
        while (i + 3 <= length) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                int start = i + 3;
                int end = nextStartCode(data, start, length);
                if (end - start > 2) {
                    int type = (data[start] >> 1) & 0x3F;
                    if (type == HEVC_NAL_PREFIX_SEI || type == HEVC_NAL_SUFFIX_SEI) {
                        byte[] found = fromSeiNal(unescape(data, start + 2, end));
                        if (found != null) {
                            return found;
                        }
                    }
                }
                i = end;
            } else {
                i++;
            }
        }
        return null;
    }

    /** The HDR10+ T.35 payload of an AV1 temporal unit (OBUs with size fields), or null. */
    static byte[] av1(byte[] data, int length) {
        int pos = 0;
        while (pos < length) {
            int header = data[pos++] & 0xFF;
            int type = (header >> 3) & 0x0F;
            boolean extension = (header & 0x04) != 0;
            boolean hasSize = (header & 0x02) != 0;
            if (extension) {
                pos++;
            }
            if (!hasSize || pos >= length) {
                return null;
            }
            long[] leb = readLeb128(data, pos, length);
            if (leb == null) {
                return null;
            }
            pos = (int) leb[1];
            long size = leb[0];
            if (size < 0 || pos + size > length) {
                return null;
            }
            int end = (int) (pos + size);
            if (type == AV1_OBU_METADATA) {
                long[] metadataType = readLeb128(data, pos, end);
                if (metadataType != null && metadataType[0] == AV1_METADATA_ITUT_T35) {
                    int payloadStart = (int) metadataType[1];
                    // The trailing bits byte (a one bit, then zeros) closes the OBU
                    int payloadEnd = end;
                    while (payloadEnd > payloadStart && data[payloadEnd - 1] == 0) {
                        payloadEnd--;
                    }
                    if (payloadEnd > payloadStart) {
                        payloadEnd--;
                    }
                    byte[] found = hdr10PlusPayload(data, payloadStart, payloadEnd);
                    if (found != null) {
                        return found;
                    }
                }
            }
            pos = end;
        }
        return null;
    }

    private static byte[] fromSeiNal(byte[] sei) {
        int pos = 0;
        // Stops before the rbsp trailing byte
        while (pos + 2 <= sei.length) {
            int payloadType = 0;
            while (pos < sei.length && (sei[pos] & 0xFF) == 0xFF) {
                payloadType += 255;
                pos++;
            }
            if (pos >= sei.length) {
                return null;
            }
            payloadType += sei[pos++] & 0xFF;
            int payloadSize = 0;
            while (pos < sei.length && (sei[pos] & 0xFF) == 0xFF) {
                payloadSize += 255;
                pos++;
            }
            if (pos >= sei.length) {
                return null;
            }
            payloadSize += sei[pos++] & 0xFF;
            if (payloadSize > sei.length - pos) {
                return null;
            }
            if (payloadType == SEI_USER_DATA_REGISTERED_T35) {
                byte[] found = hdr10PlusPayload(sei, pos, pos + payloadSize);
                if (found != null) {
                    return found;
                }
            }
            pos += payloadSize;
        }
        return null;
    }

    private static byte[] hdr10PlusPayload(byte[] data, int start, int end) {
        if (end - start < T35_HEADER_LENGTH + 1 ||
                (data[start] & 0xFF) != T35_COUNTRY_US ||
                (((data[start + 1] & 0xFF) << 8) | (data[start + 2] & 0xFF)) != T35_PROVIDER_SAMSUNG ||
                (((data[start + 3] & 0xFF) << 8) | (data[start + 4] & 0xFF)) != T35_ORIENTED_CODE ||
                (data[start + 5] & 0xFF) != T35_APPLICATION_ID) {
            return null;
        }
        return Arrays.copyOfRange(data, start, end);
    }

    /** Returns {value, nextPosition}, or null when the value runs past {@code end}. */
    private static long[] readLeb128(byte[] data, int pos, int end) {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            if (pos >= end) {
                return null;
            }
            int b = data[pos++] & 0xFF;
            value |= (long) (b & 0x7F) << (i * 7);
            if ((b & 0x80) == 0) {
                return new long[] {value, pos};
            }
        }
        return null;
    }

    private static int nextStartCode(byte[] data, int from, int length) {
        for (int i = from; i + 3 <= length; i++) {
            if (data[i + 2] > 1) {
                i += 2;
            } else if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                // A four-byte start code's leading zero belongs to no NAL
                return i > from && data[i - 1] == 0 ? i - 1 : i;
            }
        }
        return length;
    }

    /** Removes the emulation prevention bytes (00 00 03) of a NAL unit body. */
    private static byte[] unescape(byte[] data, int start, int end) {
        byte[] out = new byte[end - start];
        int n = 0;
        int zeros = 0;
        for (int i = start; i < end; i++) {
            byte b = data[i];
            if (zeros >= 2 && b == 3) {
                zeros = 0;
                continue;
            }
            out[n++] = b;
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return n == out.length ? out : Arrays.copyOf(out, n);
    }
}
