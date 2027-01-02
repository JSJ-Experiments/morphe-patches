package app.morphe.extension.shared.archive;

import app.morphe.extension.shared.innertube.PlayerResponseOuterClass.PlayerResponse;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Transient caption catalog. Never enqueue a player object or URL for persistence. */
public final class PlayerObservation {
    private record Catalog(ListeningArchive.Guard guard,long expires,List<ArchiveText.Track> tracks) {}
    private static final LinkedHashMap<String,Catalog> catalogs=new LinkedHashMap<>();

    static synchronized void clear() { catalogs.clear(); }

    static synchronized void remember(ListeningArchive.Guard guard,String video,List<ArchiveText.Track> tracks) {
        if (!guard.valid() || tracks.isEmpty()) return;
        long now=android.os.SystemClock.elapsedRealtime();
        catalogs.values().removeIf(c->c.expires<=now || !c.guard.valid());
        if (catalogs.size()>=4) catalogs.remove(catalogs.keySet().iterator().next());
        Catalog catalog=new Catalog(guard,now+300000,List.copyOf(tracks));
        catalogs.put(video,catalog);
        // Don't retain the catalog itself in a delayed task.
        app.morphe.extension.shared.Utils.runOnMainThreadDelayed(PlayerObservation::expire,300100);
        ListeningArchive.execute(false,store->{
            if (guard.valid()) TextArchive.advertised(store,ListeningArchive.historyAccount(),video);
        });
    }

    private static synchronized void expire() {
        long now=android.os.SystemClock.elapsedRealtime();
        catalogs.values().removeIf(c->c.expires<=now || !c.guard.valid());
    }

    static synchronized List<ArchiveText.Track> get(String video) {
        Catalog cat=catalogs.get(video);
        return cat!=null && cat.guard.valid() && cat.expires>android.os.SystemClock.elapsedRealtime()
                ?cat.tracks:List.of();
    }

    static ArchiveText.Track track(String video,String id,String lang,String url,boolean selected) {
        if (id==null || lang==null || url==null || url.length()>8192
                || !lang.matches("[A-Za-z0-9_-]{1,32}") || !id.matches("[a-zA-Z0-9_.:-]{1,128}")) return null;
        String safe=ArchiveText.timedUrl(url,video);
        if (safe==null) return null;
        return new ArchiveText.Track(id,lang,id.startsWith("a.") || "asr".equals(
                StreamAudioCapture.extractQueryParam(url,"kind")),safe,selected);
    }

    /** Values come from the player's direct track list, never the translation menu. */
    public static void direct(ListeningArchive.Guard guard,String video,String selected,List<String[]> items) {
        if (video==null || !AudioSegmentStore.isSafeVideoId(video) || !guard.valid()) return;
        var tracks=new ArrayList<ArchiveText.Track>();
        for (String[] entry:items) {
            var t=track(video,entry[0],entry[1],entry[2],entry[0]!=null && entry[0].equals(selected));
            if (t!=null) tracks.add(t);
        }
        remember(guard,video,tracks);
    }

    static JSONObject metadata(PlayerResponse response) throws Exception {
        var d=response.getVideoDetails();
        JSONObject out=new JSONObject().put("source","native_player");
        if (d.hasTitle()) out.put("title",ArchiveText.clean(d.getTitle(),512));
        if (d.hasChannelId()) out.put("channelId",ArchiveText.clean(d.getChannelId(),64));
        if (d.hasOwnerChannelName()) out.put("author",ArchiveText.clean(d.getOwnerChannelName(),256));
        if (d.hasLengthSeconds() && d.getLengthSeconds()>0) out.put("duration_ms",1000L*d.getLengthSeconds());
        if (d.hasMusicVideoType()) out.put("music_video_type",d.getMusicVideoType());
        if (d.hasViewCount() && !d.getViewCount().isEmpty()) out.put("viewCount",ArchiveText.clean(d.getViewCount(),32));
        if (d.hasIsPrivate() && d.getIsPrivate()) out.put("isPrivate",true);
        if (d.hasIsLiveContent() && d.getIsLiveContent()) out.put("isLiveContent",true);
        if (d.hasAllowRatings()) out.put("allowRatings",d.getAllowRatings());
        if (d.hasIsCrawlable()) out.put("isCrawlable",d.getIsCrawlable());
        if (d.getKeywordsCount()>0) {
            JSONArray tags=new JSONArray();
            for (int i=0;i<Math.min(40,d.getKeywordsCount());i++) {
                String kw=ArchiveText.clean(d.getKeywords(i),80);
                if (!kw.isEmpty()) tags.put(kw);
            }
            if (tags.length()>0) out.put("tags",tags);
        }
        if (d.hasShortDescription() && !d.getShortDescription().isEmpty()) {
            String desc=ArchiveText.clean(d.getShortDescription(),8000);
            if (!desc.isEmpty()) {
                out.put("description",desc);
                var hashtags=new JSONArray();
                var m=java.util.regex.Pattern.compile("(?<![\\p{L}\\p{N}_])#[\\p{L}\\p{N}_]{1,64}").matcher(desc);
                while (m.find() && hashtags.length()<32) hashtags.put(m.group());
                if (hashtags.length()>0) out.put("hashtags",hashtags);
                var chapters=ArchiveText.extractChapters(desc);
                if (chapters.length()>=2) out.put("chapters",chapters);
            }
        }
        if (response.hasPlayabilityStatus()) {
            var ps=response.getPlayabilityStatus();
            if (ps.hasStatus()) {
                switch (ps.getStatus()) {
                    case OK -> out.put("availability","available");
                    case LIVE_STREAM_OFFLINE -> out.put("availability","live_offline");
                    case UNPLAYABLE, ERROR -> {
                        String reason=ps.hasReason()?ps.getReason():"";
                        if (reason.contains("private")) out.put("availability","private");
                        else if (reason.contains("removed") || reason.contains("deleted")) out.put("availability","deleted");
                        else if (reason.contains("country")) out.put("availability","region_restricted");
                        else out.put("availability","unplayable");
                    }
                    default -> {}
                }
            }
        }
        JSONArray offered=new JSONArray();
        for (var f:response.getStreamingData().getAdaptiveFormatsList()) {
            if (!f.hasItag()) continue;
            JSONObject fmt=new JSONObject().put("itag",f.getItag());
            if (f.hasWidth()) fmt.put("width",f.getWidth());
            if (f.hasHeight()) fmt.put("height",f.getHeight());
            if (f.hasFps()) fmt.put("fps",f.getFps());
            if (f.hasBitrate()) fmt.put("bitrate_bps",f.getBitrate());
            if (f.hasAverageBitrate()) fmt.put("avg_bitrate_bps",f.getAverageBitrate());
            if (f.hasQualityLabel()) fmt.put("qualityLabel",ArchiveText.clean(f.getQualityLabel(),32));
            if (f.hasMimeType()) fmt.put("mimeType",ArchiveText.clean(f.getMimeType(),64));
            if (f.hasContentLength() && f.getContentLength()>0) fmt.put("content_length",f.getContentLength());
            if (f.hasApproxDurationMs() && f.getApproxDurationMs()>0) fmt.put("approx_duration_ms",f.getApproxDurationMs());
            if (f.hasAudioSampleRate()) fmt.put("sample_rate_hz",f.getAudioSampleRate());
            if (f.hasAudioChannels()) fmt.put("channels",f.getAudioChannels());
            if (f.hasAudioTrack()) {
                var at=f.getAudioTrack();
                if (at.hasId()) fmt.put("audio_track_id",ArchiveText.clean(at.getId(),32));
                if (at.hasDisplayName()) fmt.put("audio_track_name",ArchiveText.clean(at.getDisplayName(),64));
                if (at.hasAudioIsDefault() && at.getAudioIsDefault()) fmt.put("audio_default",true);
                if (at.hasIsAutoDubbed() && at.getIsAutoDubbed()) fmt.put("auto_dubbed",true);
            }
            offered.put(fmt);
            if (offered.length()>=40) break;
        }
        if (offered.length()>0) out.put("offered",offered);
        if (response.hasPlayerConfig()) {
            var pc=response.getPlayerConfig();
            JSONObject cfg=new JSONObject();
            if (pc.hasExoPlayerConfig()) {
                var exo=pc.getExoPlayerConfig();
                if (exo.hasMaxReadAheadMediaTimeMs() && exo.getMaxReadAheadMediaTimeMs()>0)
                    cfg.put("max_readahead_ms",exo.getMaxReadAheadMediaTimeMs());
                if (exo.hasLowWatermarkMs() && exo.getLowWatermarkMs()>0)
                    cfg.put("low_watermark_ms",exo.getLowWatermarkMs());
                if (exo.hasHighWatermarkMs() && exo.getHighWatermarkMs()>0)
                    cfg.put("high_watermark_ms",exo.getHighWatermarkMs());
            }
            if (pc.hasAudioConfig()) {
                var ac=pc.getAudioConfig();
                if (ac.hasLoudnessDb()) out.put("loudness_db",Math.round(ac.getLoudnessDb()*100.0)/100.0);
                if (ac.hasPerceptualLoudnessDb())
                    out.put("perceptual_loudness_db",Math.round(ac.getPerceptualLoudnessDb()*100.0)/100.0);
                if (ac.hasMuteOnStart() && ac.getMuteOnStart()) cfg.put("mute_on_start",true);
            }
            if (cfg.length()>0) out.put("player_config",cfg);
        }
        return out;
    }

    static void accept(ListeningArchive.Guard guard,TextArchive.Scope scope,PlayerResponse response) throws Exception {
        String video=response.getVideoDetails().getVideoId();
        if (!AudioSegmentStore.isSafeVideoId(video) || !scope.valid()) return;
        var candidates=new ArrayList<ArchiveText.Track>();
        for (var t:response.getCaptions().getPlayerCaptionsTracklistRenderer().getCaptionTracksList()) {
            var value=track(video,t.getVssId(),t.getLanguageCode(),t.getBaseUrl(),false);
            if (value!=null) candidates.add(value);
            if (candidates.size()>=64) break;
        }
        remember(guard,video,candidates);
        String fields=metadata(response).toString();
        ListeningArchive.execute(false,store->TextArchive.passive(store,scope,video,fields,null,null));
    }
}
