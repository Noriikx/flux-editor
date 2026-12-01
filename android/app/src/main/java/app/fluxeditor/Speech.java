package app.fluxeditor;

import android.content.Context;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Text to speech with the phone's own voices (Google's natural voices on most phones).
 * Flux's voice names are matched to similar voices on the phone.
 */
class Speech {
    private final TextToSpeech tts;
    private final CountDownLatch init = new CountDownLatch(1);
    private volatile int status = TextToSpeech.ERROR;

    // Flux voice → wanted accent and whether it's a man's voice; the phone's voice list is searched for the best match
    private static final String[][] WANT = {
            {"ava", "US", "f"}, {"lily", "US", "f"}, {"nora", "GB", "f"}, {"isla", "GB", "f"},
            {"jack", "US", "m"}, {"leo", "US", "m"}, {"max", "US", "m"}, {"grant", "US", "m"}, {"alfie", "GB", "m"}
    };
    // Google's voice codes (which are women's or men's voices)
    private static final String[] MALE = {"iol", "iom", "tpd", "gbb", "gbd", "rjs", "tpc-network", "sfg-male"};
    private static final String[] FEMALE = {"sfg", "iob", "iog", "tpf", "gba", "gbc", "gbg", "tpc"};

    Speech(Context c) {
        tts = new TextToSpeech(c.getApplicationContext(), (s) -> { status = s; init.countDown(); });
    }
    void ready() throws Exception {
        if (!init.await(15, TimeUnit.SECONDS) || status != TextToSpeech.SUCCESS) throw new Exception("This phone has no text-to-speech voices. Install \"Speech Services by Google\" from the Play Store.");
    }
    void close() { try { tts.shutdown(); } catch (Exception ignored) { } }

    private static boolean has(String name, String[] list) { for (String s : list) if (name.contains("-x-" + s)) return true; return false; }

    private List<Voice> english(String country) {
        List<Voice> out = new ArrayList<>();
        Set<Voice> all = tts.getVoices();
        if (all == null) return out;
        for (Voice v : all) {
            Locale l = v.getLocale();
            if (l == null || !"en".equals(l.getLanguage())) continue;
            if (country != null && !country.equalsIgnoreCase(l.getCountry())) continue;
            if (v.getFeatures() != null && v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
            out.add(v);
        }
        // offline voices first, then the most natural ones
        out.sort((a, b) -> {
            int na = a.isNetworkConnectionRequired() ? 1 : 0, nb = b.isNetworkConnectionRequired() ? 1 : 0;
            if (na != nb) return na - nb;
            return b.getQuality() - a.getQuality();
        });
        return out;
    }

    private Voice pick(String id) {
        String country = "US", sex = "f";
        int index = 0, same = 0;
        for (String[] w : WANT) {
            if (w[0].equals(id)) { country = w[1]; sex = w[2]; index = same; break; }
            same++;
        }
        // count how many earlier Flux voices share the accent and sex, so they get different phone voices
        index = 0;
        for (String[] w : WANT) { if (w[0].equals(id)) break; if (w[1].equals(country) && w[2].equals(sex)) index++; }
        List<Voice> list = english(country);
        if (list.isEmpty()) list = english(null);
        if (list.isEmpty()) return null;
        List<Voice> match = new ArrayList<>();
        for (Voice v : list) {
            String n = v.getName().toLowerCase(Locale.ROOT);
            boolean male = has(n, MALE) || n.contains("male") && !n.contains("female");
            boolean female = has(n, FEMALE) || n.contains("female");
            if (sex.equals("m") ? male : female && !male) match.add(v);
        }
        if (match.isEmpty()) match = list;
        return match.get(index % match.size());
    }

    JSONArray voices() throws Exception {
        JSONArray a = new JSONArray();
        for (String[] w : WANT) {
            Voice v = pick(w[0]);
            a.put(new JSONObject().put("id", w[0]).put("voice", v == null ? "" : v.getName()).put("network", v != null && v.isNetworkConnectionRequired()));
        }
        return a;
    }

    /** speaks the text into a WAV file; answers the file's path */
    synchronized String speak(String text, String id, float rate, File out) throws Exception {
        out.getParentFile().mkdirs();
        Voice v = pick(id);
        if (v != null) tts.setVoice(v); else tts.setLanguage(Locale.US);
        tts.setSpeechRate(Math.max(0.5f, Math.min(2f, rate <= 0 ? 1f : rate)));
        tts.setPitch(1f);
        final CountDownLatch done = new CountDownLatch(1);
        final String[] err = {null};
        final String uid = "flux" + System.nanoTime();
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String u) { }
            @Override public void onDone(String u) { if (uid.equals(u)) done.countDown(); }
            @Override public void onError(String u) { if (uid.equals(u)) { err[0] = "The voice couldn’t be made."; done.countDown(); } }
            @Override public void onError(String u, int code) {
                if (!uid.equals(u)) return;
                err[0] = code == TextToSpeech.ERROR_NETWORK || code == TextToSpeech.ERROR_NETWORK_TIMEOUT ? "This voice needs the internet. Check your connection." : "The voice couldn’t be made (" + code + ").";
                done.countDown();
            }
        });
        Bundle params = new Bundle();
        if (out.exists()) out.delete();
        int r = tts.synthesizeToFile(text, params, out, uid);
        if (r != TextToSpeech.SUCCESS) throw new Exception("The voice couldn’t be made.");
        if (!done.await(120, TimeUnit.SECONDS)) throw new Exception("The voice took too long.");
        if (err[0] != null) throw new Exception(err[0]);
        if (!out.exists() || out.length() < 100) throw new Exception("The voice came out empty.");
        return out.getAbsolutePath();
    }
}
