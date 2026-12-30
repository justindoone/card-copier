package home.cardcopier;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

/** Soft synthesised sounds: a rising two-note chime for success, a low pair for "no", a tick when a card is felt. */
final class Chime {
    private static final int RATE = 44100;
    private AudioTrack ok;
    private AudioTrack no;
    private AudioTrack tick;

    Chime() {
        try {
            ok = tone(new float[]{1318.5f, 1975.5f}, new float[]{0f, 0.09f}, 0.30f, 0.11f);
            no = tone(new float[]{392f, 293.7f}, new float[]{0f, 0.12f}, 0.34f, 0.10f);
            tick = tone(new float[]{2349.3f}, new float[]{0f}, 0.12f, 0.018f);
        } catch (RuntimeException e) {
            release(); // no sound on this phone; everything else still works
        }
    }

    void ok() {
        play(ok);
    }

    void no() {
        play(no);
    }

    void tick() {
        play(tick);
    }

    private static void play(AudioTrack t) {
        if (t == null) {
            return;
        }
        try {
            if (t.getPlayState() != AudioTrack.PLAYSTATE_STOPPED) {
                t.stop();
            }
            t.reloadStaticData();
            t.play();
        } catch (IllegalStateException ignored) {
            // sound isn't important
        }
    }

    void release() {
        for (AudioTrack t : new AudioTrack[]{ok, no, tick}) {
            if (t != null) {
                t.release();
            }
        }
        ok = null;
        no = null;
        tick = null;
    }

    /** Notes (Hz) starting at the given times (s), each a soft bell: quick attack, exponential decay. */
    private static AudioTrack tone(float[] freqs, float[] starts, float volume, float decay) {
        float tailSeconds = decay * 6f;
        int n = (int) ((starts[starts.length - 1] + tailSeconds) * RATE);
        float[] mixBuf = new float[n];
        for (int k = 0; k < freqs.length; k++) {
            int s0 = (int) (starts[k] * RATE);
            double w = 2 * Math.PI * freqs[k] / RATE;
            for (int i = s0; i < n; i++) {
                double t = (i - s0) / (double) RATE;
                double env = t < 0.004 ? t / 0.004 : Math.exp(-(t - 0.004) / decay);
                double x = Math.sin(w * (i - s0)) + 0.22 * Math.sin(2 * w * (i - s0)) + 0.06 * Math.sin(3 * w * (i - s0));
                mixBuf[i] += (float) (env * x);
            }
        }
        float peak = 0f;
        for (float v : mixBuf) {
            peak = Math.max(peak, Math.abs(v));
        }
        short[] pcm = new short[n];
        for (int i = 0; i < n; i++) {
            pcm[i] = (short) Math.round(mixBuf[i] / Math.max(peak, 1e-6f) * volume * 32767);
        }
        AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(n * 2)
                .build();
        t.write(pcm, 0, n);
        return t;
    }
}
