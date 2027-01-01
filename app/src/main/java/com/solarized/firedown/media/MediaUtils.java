package com.solarized.firedown.media;



import com.google.common.base.CharMatcher;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;


public class MediaUtils {

    private static final String SEPARATOR = "\r\n";


    public static int compare(String q2, String q1){
        try{
            return Integer.compare(Integer.parseInt(q2), Integer.parseInt(q1));
        }catch (NumberFormatException e){
            return 0;
        }
    }


    /**
     * A sampling rate in Hz as people read it: 44100 → "44.1 kHz",
     * 48000 → "48 kHz", 22050 → "22.05 kHz". It was printed as "%d Khz" over the raw Hz value,
     * so a tile read "44100 Khz" (and the stream description "44100 kHz").
     * Locale.US: the value is parsed back by {@link #sampleRateHz(String)}.
     */
    public static String formatSampleRate(int hz) {
        return new DecimalFormat("0.###", DecimalFormatSymbols.getInstance(Locale.US))
                .format(hz / 1000.0) + " kHz";
    }

    /**
     * Inverse of {@link #formatSampleRate(int)} for sorting audio streams;
     * also reads the legacy "44100 Khz" form. 0 when unparseable. (The old
     * comparator parsed "44100 " with its trailing space, which always threw,
     * so audio streams were never actually sorted.)
     */
    static int sampleRateHz(String info) {
        if (info == null) {
            return 0;
        }
        try {
            if (info.contains("Khz")) {
                return Integer.parseInt(info.replace("Khz", "").trim());
            }
            return (int) Math.round(Double.parseDouble(info.replace("kHz", "").trim()) * 1000.0);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public static Comparator<StreamEntity> StreamComparator = (o1, o2) -> {
        if(o1.getCodecType() == StreamInfo.CodecType.VIDEO.getValue() && o2.getCodecType() == StreamInfo.CodecType.VIDEO.getValue()){
            String q1 = o1.getInfo() != null ? CharMatcher.inRange('0', '9').retainFrom(o1.getInfo()) : null;
            String q2 = o2.getInfo() != null ? CharMatcher.inRange('0', '9').retainFrom(o2.getInfo()) : null;
            if(q1 != null && q2 != null){
                return compare(q2, q1);
            }
            return 0;
        }else if(o1.getCodecType() == StreamInfo.CodecType.AUDIO.getValue() && o2.getCodecType() == StreamInfo.CodecType.AUDIO.getValue()){
            return Integer.compare(sampleRateHz(o2.getInfo()), sampleRateHz(o1.getInfo()));
        }else{
            String q1 = o1.getInfo() != null  ? CharMatcher.inRange('0', '9').retainFrom(o1.getInfo()) : null;
            String q2 = o2.getInfo() != null ? CharMatcher.inRange('0', '9').retainFrom(o2.getInfo()) : null;
            if(q1 != null && q2 != null){
                return compare(q2, q1);
            }
            return 0;
        }
    };

    public static Map<String,String> stringToMap(String headers){

        Map<String, String> headersMap = new HashMap<>();

        if(headers != null){
            String[] headersRaw = headers.split(SEPARATOR);

            for(String s : headersRaw){
                String[] array = s.split("=", 2);
                if(array.length >= 2){
                    String key = array[0];
                    String value = array[1];
                    headersMap.put(key, value);
                }
            }
        }


        return headersMap;
    }

    /**
     * Formats a duration expressed in microseconds.
     *
     * Both call paths feed microseconds: FFprobe metadata is natively µs, and
     * the JS extraction path (background.js → JsonHelper → GeckoInspectTask)
     * converts ms to µs before storing. Earlier code used a heuristic to
     * disambiguate ms from µs, but the threshold misclassified short videos
     * (e.g. a 10-second clip stored as 10 000 000 µs failed the strict
     * `> 10_000_000` check and was formatted as 02:46:40).
     */
    public static String getFileDuration(long us) {
        if (us <= 0) return "00:00:00.00";

        long ms = us / 1000;
        long hours = TimeUnit.MILLISECONDS.toHours(ms);
        long minutes = TimeUnit.MILLISECONDS.toMinutes(ms) - TimeUnit.HOURS.toMinutes(hours);
        long seconds = TimeUnit.MILLISECONDS.toSeconds(ms) - TimeUnit.MINUTES.toSeconds(TimeUnit.MILLISECONDS.toMinutes(ms));

        if (hours > 0 || minutes > 0 || seconds > 0) {
            return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds);
        }

        long centis = (ms - TimeUnit.SECONDS.toMillis(TimeUnit.MILLISECONDS.toSeconds(ms))) / 10;
        return String.format(Locale.US, "%02d:%02d:%02d.%02d", hours, minutes, seconds, centis);
    }


}
