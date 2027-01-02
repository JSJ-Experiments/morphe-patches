package app.morphe.extension.shared.archive;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * One bounded observation per response. Counts bytes delivered to the media hook, not
 * socket bytes. UMP headers are evidence of requested formats, not actual playback.
 */
final class StreamMetrics {
    final String transport;
    final String client;
    final String edge;
    final long started;
    private String video;
    private boolean mixed;
    private long bytes, first = -1, media = -1, last;
    private int audio, videoFormat, audioChanges, videoChanges;
    private String tags;
    private boolean differentTracks;
    private boolean drc;
    private long audioMs;
    private int initHeaders, missingIdentity, truncatedMedia;
    private long firstSequence = -1;

    void audioHeader(boolean init, long sequence, boolean identified) {
        if (init) initHeaders++;
        else if (sequence >= 0 && firstSequence < 0) firstSequence = sequence;
        if (!identified) missingIdentity++;
    }

    private int initReceived=-1, mediaReceived=-1, mediaParts, unmatched, ended;
    private long initExpected, mediaExpected, mediaOffset;
    private int seenTypesLow, seenTypesHigh;
    private boolean compressedInit, clusterStart;

    void umpPart(long type) {
        if (type>=0 && type<32) seenTypesLow |= 1 << type;
        else if (type>=32 && type<64) seenTypesHigh |= 1 << (type-32);
        if (type==21) mediaParts++;
        if (type==22) ended++;
    }

    void unmatchedMedia() { unmatched++; }

    void truncatedMedia(boolean init,long expected,int received,long offset,byte[] data) {
        truncatedMedia++;
        if (init && initReceived<0) {
            initReceived=received;
            initExpected=expected;
            compressedInit=received>=2 && data[0]==31 && data[1]==(byte)139;
        } else if (!init && mediaReceived<0) {
            mediaReceived=received;
            mediaExpected=expected;
            mediaOffset=offset;
            clusterStart=received>=4 && data[0]==31 && data[1]==67 && data[2]==(byte)182 && data[3]==117;
        }
    }
    private int status, errors;
    private long backoff = -1, audioAhead = -1, videoAhead = -1;

    StreamMetrics(String url, String transport, String hint, long started) {
        this.transport = transport;
        this.started = started;
        this.video = AudioSegmentStore.isSafeVideoId(hint) ? hint : null;
        String c = StreamAudioCapture.extractQueryParam(url, "c");
        client = c == null ? null : switch (c) {
            case "ANDROID", "ANDROID_MUSIC", "ANDROID_VR", "ANDROID_CREATOR", "ANDROID_TESTSUITE",
                 "IOS", "IOS_MUSIC", "WEB", "WEB_REMIX", "MWEB", "VISIONOS", "TVHTML5_SIMPLY", "TVHTML5", "TVHTML5_SIMPLY_EMBEDDED_PLAYER" -> c;
            default -> null;
        };
        drc = "1".equals(StreamAudioCapture.extractQueryParam(url, "drc"));
        edge = edgeName(url);
    }

    // Retain only an expected Googlevideo edge label. Never keep URLs or request headers.
    private static String edgeName(String url) {
        int start = url.indexOf("://") + 3, end = url.indexOf('/', start);
        if (start < 3 || end < start || end - start > 96 || !url.startsWith("r", start)) return null;
        String suffix = ".googlevideo.com";
        int dot = end - suffix.length();
        if (dot <= start || !url.startsWith(suffix, dot)) return null;
        int i = start + (url.startsWith("rr", start) ? 2 : 1);
        int digits = i;
        while (i < dot && url.charAt(i) >= '0' && url.charAt(i) <= '9') i++;
        if (i == digits || !url.startsWith("---sn-", i) || i + 6 >= dot) return null;
        for (i += 6; i < dot; i++) {
            char ch = url.charAt(i);
            if (!(ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' || ch == '-')) return null;
        }
        return url.substring(start, end);
    }

    void chunk(int size, long now) {
        if (size <= 0) return;
        if (first < 0) first = now;
        last = now;
        bytes += size;
    }

    void media() {
        if (media < 0) media = last;
    }

    private static String videoCodec(int itag) {
        return switch (itag) {
            case 133, 134, 135, 136, 137, 160, 264, 266, 298, 299 -> "avc";
            case 242, 243, 244, 247, 248, 271, 272, 278, 302, 303, 308, 313, 315,
                    330, 331, 332, 333, 334, 335, 336, 337 -> "vp9";
            case 394, 395, 396, 397, 398, 399, 400, 401, 402, 571 -> "av1";
            default -> null;
        };
    }

    void videoFormat(int itag) {
        if (videoCodec(itag) == null) return;
        if (videoFormat != 0 && videoFormat != itag) videoChanges++;
        videoFormat = itag;
    }

    void audioFormat(String id, int itag, String xtags) {
        if (video == null) video = id;
        else if (!video.equals(id)) mixed = true;
        if (tags != null && !tags.equals(xtags)) differentTracks = true;
        if (audio != 0 && audio != itag) audioChanges++;
        audio = itag;
        if (!drc && xtags != null && xtags != tags) {
            for (int i = xtags.indexOf("drc=1"); i >= 0; i = xtags.indexOf("drc=1", i + 5)) {
                if ((i == 0 || "&;,:".indexOf(xtags.charAt(i - 1)) >= 0)
                        && (i + 5 == xtags.length() || "&;,:".indexOf(xtags.charAt(i + 5)) >= 0)) {
                    drc = true;
                    break;
                }
            }
        }
        tags = xtags;
    }

    void completedAudio(long durationMs) {
        if (durationMs > 0 && durationMs <= 600_000) audioMs += durationMs;
    }

    void protection(long value) {
        // Preserve the most severe status even if a later control message reports OK.
        if (value >= 1 && value <= 3) status = Math.max(status, (int) value);
    }

    void error() { errors++; }

    void policy(long audio, long video, long delay) {
        if (audio >= 0) audioAhead = audio;
        if (video >= 0) videoAhead = video;
        if (delay >= 0) backoff = delay;
    }

    String videoId() {
        return !mixed && AudioSegmentStore.isSafeVideoId(video) ? video : "";
    }

    JSONObject payload() throws JSONException {
        JSONObject out = new JSONObject().put("transport", transport).put("client", client).put("edge", edge)
                .put("bytes", bytes).put("mixed_items", mixed);
        if (first >= 0) out.put("ttfb_ms", first - started);
        if (media >= 0) out.put("first_media_ms", media - started);
        long elapsed = last - started;
        if (bytes > 0) out.put("observed_ms", elapsed);
        if (elapsed > 0 && bytes > 0) {
            out.put("kb_per_s", bytes / (double) elapsed);
            if (audioMs > 0) out.put("audio_seconds_per_s", audioMs / (double) elapsed);
        }
        if (initHeaders > 0) out.put("audio_init_headers", initHeaders);
        if (firstSequence >= 0) out.put("first_audio_sequence", firstSequence);
        if (missingIdentity > 0) out.put("unidentified_audio_headers", missingIdentity);
        if (truncatedMedia > 0) {
            out.put("truncated_audio_parts",truncatedMedia).put("ump_media_parts",mediaParts)
                    .put("ump_unmatched_parts",unmatched).put("ump_end_parts",ended)
                    .put("ump_types_low",Integer.toHexString(seenTypesLow))
                    .put("ump_types_high",Integer.toHexString(seenTypesHigh));
            if (initReceived>=0) out.put("init_received",initReceived).put("init_expected",initExpected)
                    .put("gzip_init",compressedInit);
            if (mediaReceived>=0) out.put("segment_received",mediaReceived).put("segment_expected",mediaExpected)
                    .put("segment_offset",mediaOffset).put("cluster_start",clusterStart);
        }
        if (audio > 0) {
            out.put("audio_itag", audio).put("audio_changes", audioChanges)
                    .put("multiple_tracks", differentTracks);
            if (drc) out.put("drc", true);
            String codec = switch (audio) {
                case 249, 250, 251, 600, 774 -> "opus";
                case 139, 140, 141, 256, 258, 599 -> "aac";
                case 171, 172 -> "vorbis";
                default -> null;
            };
            if (codec != null) out.put("audio_codec", codec);
            if (tags != null && !tags.isEmpty()) {
                out.put("track_key", AudioItags.trackKey(tags));
            }
        }
        if (videoFormat > 0) out.put("video_itag", videoFormat).put("video_codec", videoCodec(videoFormat))
                .put("video_changes", videoChanges);
        if (status != 0) out.put("protection", switch (status) {
            case 1 -> "OK";
            case 2 -> "ATTESTATION_PENDING";
            default -> "ATTESTATION_REQUIRED";
        });
        if (errors > 0) out.put("sabr_errors", errors);
        if (backoff >= 0) out.put("backoff_ms", backoff);
        if (audioAhead >= 0) out.put("audio_readahead_ms", audioAhead);
        if (videoAhead >= 0) out.put("video_readahead_ms", videoAhead);
        return out;
    }
}
