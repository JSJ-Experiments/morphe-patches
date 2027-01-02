package app.morphe.extension.shared.archive;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

/** Pure allowlist. Caption locators are ephemeral and never serialized. */
final class ArchiveText {
    record Track(String id, String language, boolean automatic, String url, boolean selected) {}
    record Cue(long start, long duration, String text) {}

    static void append(ByteArrayOutputStream output,ByteBuffer data,int start) {
        int size=data.position()-start;
        if (start<0 || size<0 || size>1024*1024-output.size()) throw new IllegalArgumentException();
        appendBounded(output,data,start,size);
    }

    static void appendBounded(ByteArrayOutputStream output,ByteBuffer data,int start,int count) {
        if (start<0 || count<=0 || start+count>data.position()) return;
        ByteBuffer copy=data.duplicate();
        copy.position(start);
        byte[] buffer=new byte[count];
        copy.get(buffer);
        output.write(buffer,0,count);
    }

    static String clean(String value,int limit) {
        if (value == null || value.isEmpty()) return "";
        String text = value.substring(0,Math.min(value.length(),limit));
        return text.replaceAll("(?i)https?://[^\\s]+","[link]");
    }

    private static void field(JSONObject out,JSONObject source,String key,String name,int limit) throws Exception {
        if (source==null || source.isNull(key)) return;
        Object value=source.opt(key);
        if (value instanceof String s && !s.isEmpty()) out.put(name,clean(s,limit));
        if (value instanceof Number || value instanceof Boolean) out.put(name,value);
    }

    static JSONObject metadata(JSONObject response,String video) throws Exception {
        JSONObject result=new JSONObject();
        JSONObject d=response.optJSONObject("videoDetails");
        if (d!=null && !video.equals(d.optString("videoId"))) throw new IllegalArgumentException();
        for (String key:new String[]{"title","author","channelId","lengthSeconds","viewCount","isLiveContent",
                "isLive","isPrivate","isUnpluggedCorpus","isUpcoming","isPostLiveDvr","averageRating",
                "likeCount","commentCount","defaultAudioLanguage","defaultLanguage","isVerified","subscriberCount"})
            field(result,d,key,key,512);
        field(result,d,"shortDescription","description",8000);
        if (result.has("description")) {
            String desc=result.getString("description");
            var tags=new JSONArray();
            var matcher=java.util.regex.Pattern.compile("(?<![\\p{L}\\p{N}_])#[\\p{L}\\p{N}_]{1,64}")
                    .matcher(desc);
            while (matcher.find() && tags.length()<32) tags.put(matcher.group());
            if (tags.length()>0) result.put("hashtags",tags);
            var chapters=extractChapters(desc);
            if (chapters.length()>=2) result.put("chapters",chapters);
        }
        JSONArray keywords=d==null?null:d.optJSONArray("keywords");
        if (keywords!=null) {
            JSONArray tags=new JSONArray();
            for (int i=0;i<Math.min(keywords.length(),40);i++) {
                if (keywords.opt(i) instanceof String tag) tags.put(clean(tag,80));
            }
            if (tags.length()>0) result.put("tags",tags);
        }
        JSONObject micro=response.optJSONObject("microformat");
        if (micro!=null) micro=micro.optJSONObject("playerMicroformatRenderer");
        for (String key:new String[]{"publishDate","uploadDate","category","ownerChannelName","externalChannelId",
                "isFamilySafe","defaultAudioLanguage","location","isUnlisted"})
            field(result,micro,key,key,256);
        if (micro!=null) {
            String channel=micro.optString("ownerProfileUrl","");
            int pos=channel.indexOf("/@");
            if (pos>=0 && channel.substring(pos+1).matches("@[\\p{L}\\p{N}_.-]{1,100}"))
                result.put("handle",channel.substring(pos+1));
            JSONObject live=micro.optJSONObject("liveBroadcastDetails");
            for (String key:new String[]{"startTimestamp","endTimestamp","scheduledStartTime","isLiveNow","concurrentViewers"})
                field(result,live,key,key,64);
        }
        JSONObject config=response.optJSONObject("playerConfig");
        if (config!=null) field(result,config.optJSONObject("audioConfig"),"loudnessDb","loudness_db",24);
        JSONObject streaming=response.optJSONObject("streamingData");
        JSONArray formats=streaming==null?null:streaming.optJSONArray("adaptiveFormats");
        if (formats!=null) {
            JSONArray offered=new JSONArray();
            for (int i=0;i<Math.min(formats.length(),40);i++) {
                JSONObject f=formats.optJSONObject(i), fmt=new JSONObject();
                for (String key:new String[]{"itag","width","height","fps","qualityLabel","audioQuality","loudnessDb"})
                    field(fmt,f,key,key,48);
                if (f!=null) field(fmt,f.optJSONObject("colorInfo"),"transferCharacteristics","transfer",48);
                if (fmt.length()>0) offered.put(fmt);
            }
            if (offered.length()>0) result.put("offered",offered);
        }
        JSONObject status=response.optJSONObject("playabilityStatus");
        if (status!=null) {
            switch(status.optString("reason")) {
                case "This video is private", "This video is private." -> result.put("availability","private");
                case "This video has been removed by the uploader.", "This video has been deleted." ->
                        result.put("availability","deleted");
                case "The uploader has not made this video available in your country." ->
                        result.put("availability","region_restricted");
            }
        }
        if (status!=null && "OK".equals(status.optString("status"))) result.put("availability","available");
        if (d!=null && d.optBoolean("isPrivate")) result.put("availability","private");
        return result;
    }

    private static final java.util.regex.Pattern CHAPTER_LINE=java.util.regex.Pattern.compile(
            "^\\s*(?:[-*•]\\s*)?(?:(\\d{1,2}):)?(\\d{1,2}):(\\d{2})\\s*(?:[-–—:|]\\s*|\\s+)(.+?)\\s*$");

    static JSONArray extractChapters(String description) throws Exception {
        JSONArray out=new JSONArray();
        long prev=-1;
        for (String line:description.split("\\R")) {
            if (out.length()>=64) break;
            var m=CHAPTER_LINE.matcher(line);
            if (!m.matches()) continue;
            long h=m.group(1)==null?0:Long.parseLong(m.group(1));
            long min=Long.parseLong(m.group(2)), sec=Long.parseLong(m.group(3));
            if (sec>=60 || (m.group(1)!=null && min>=60)) continue;
            long ms=(h*3600L+min*60L+sec)*1000L;
            String title=clean(m.group(4),120);
            if (ms<=prev || title.isEmpty()) continue;
            prev=ms;
            out.put(new JSONObject().put("start_ms",ms).put("title",title));
        }
        return out;
    }

    static String timedUrl(String url,String video) {
        try {
            URI u=URI.create(url);
            if (!"https".equalsIgnoreCase(u.getScheme()) || u.getUserInfo()!=null || u.getPort()!=-1
                    || !("www.youtube.com".equals(u.getHost()) || "music.youtube.com".equals(u.getHost())
                    || "youtube.com".equals(u.getHost())) || !"/api/timedtext".equals(u.getRawPath())
                    || u.getRawFragment()!=null || u.getRawQuery()==null) return null;
            boolean bound=false;
            StringBuilder dest=new StringBuilder(url.substring(0,url.indexOf('?'))).append('?');
            for (String pair:u.getRawQuery().split("&")) {
                if (pair.startsWith("v=")) {
                    if (bound || !pair.equals("v="+video)) return null;
                    bound=true;
                }
                if (!pair.startsWith("fmt=")) dest.append(pair).append('&');
            }
            return bound?dest.append("fmt=json3").toString():null;
        } catch (RuntimeException ignored) { return null; }
    }

    private static boolean english(String lang) {
        return "en".equals(lang) || lang.startsWith("en-");
    }

    static int rank(Track t,String manual) {
        if (!manual.isEmpty() && manual.equals(t.id)) return 0;
        if (t.selected) return 1;
        if (t.automatic) return english(t.language)?2:3;
        return english(t.language)?4:5;
    }

    static List<Track> tracks(JSONObject player,String video,String manual) {
        JSONObject c=player.optJSONObject("captions");
        if (c!=null) c=c.optJSONObject("playerCaptionsTracklistRenderer");
        JSONArray tracks=c==null?null:c.optJSONArray("captionTracks");
        if (tracks==null) return List.of();
        JSONArray audio=c.optJSONArray("audioTracks");
        JSONObject selected=audio==null?null:audio.optJSONObject(c.optInt("defaultAudioTrackIndex",0));
        int index=selected==null?-1:selected.optInt("defaultCaptionTrackIndex",-1);
        // A list of available tracks is not evidence that YouTube chose its first item.
        var seen=new LinkedHashMap<String,Track>();
        for (int i=0;i<Math.min(tracks.length(),64);i++) {
            JSONObject t=tracks.optJSONObject(i);
            if (t==null) continue;
            String url=timedUrl(t.optString("baseUrl"),video);
            String lang=t.optString("languageCode");
            boolean automatic="asr".equals(t.optString("kind"));
            String id=t.optString("vssId",(automatic?"a.":".")+lang);
            if (url!=null && lang.matches("[a-zA-Z0-9_-]{1,32}") && id.matches("[a-zA-Z0-9_.:-]{1,128}"))
                seen.putIfAbsent(id,new Track(id,lang,automatic,url,i==index));
        }
        var result=new ArrayList<>(seen.values());
        result.sort(Comparator.comparingInt(t->rank(t,manual)));
        return result;
    }

    static List<Cue> cues(JSONObject json) {
        List<Cue> cues=new ArrayList<>();
        JSONArray events=json.optJSONArray("events");
        if (events==null || events.length()>20000) return cues;
        for (int i=0;i<events.length();i++) {
            JSONObject e=events.optJSONObject(i);
            if (e==null) continue;
            long start=e.optLong("tStartMs",-1), duration=e.optLong("dDurationMs",-1);
            JSONArray segments=e.optJSONArray("segs");
            if (start<0 || segments==null) continue;
            StringBuilder text=new StringBuilder();
            for (int j=0;j<segments.length();j++) {
                JSONObject seg=segments.optJSONObject(j);
                if (seg!=null) text.append(seg.optString("utf8",""));
            }
            if (!text.toString().trim().isEmpty()) cues.add(new Cue(start,duration,clean(text.toString(),1500)));
        }
        return cues;
    }

    static List<Cue> xmlCues(String source) throws Exception {
        var cues=new ArrayList<Cue>();
        if (source.contains("<!DOCTYPE") || source.contains("<!ENTITY")) return cues;
        var xml=android.util.Xml.newPullParser();
        xml.setInput(new java.io.StringReader(source));
        StringBuilder text=null;
        long start=0,duration=-1;
        for (int token=xml.next();token!=org.xmlpull.v1.XmlPullParser.END_DOCUMENT;token=xml.next()) {
            if (token==org.xmlpull.v1.XmlPullParser.TEXT && text!=null) {
                text.append(xml.getText());
                continue;
            }
            boolean legacy="text".equals(xml.getName());
            if (!legacy && !"p".equals(xml.getName())) continue;
            if (token==org.xmlpull.v1.XmlPullParser.START_TAG) {
                text=new StringBuilder();
                String a=xml.getAttributeValue(null,legacy?"start":"t"), d=xml.getAttributeValue(null,legacy?"dur":"d");
                start=a==null?-1:Math.round(Double.parseDouble(a)*(legacy?1000:1));
                duration=d==null?-1:Math.round(Double.parseDouble(d)*(legacy?1000:1));
            } else if (token==org.xmlpull.v1.XmlPullParser.END_TAG && text!=null) {
                if (start>=0 && !text.toString().trim().isEmpty()) cues.add(new Cue(start,duration,clean(text.toString(),1500)));
                text=null;
            }
            if (cues.size()>20000) throw new IllegalArgumentException();
        }
        return cues;
    }

}
