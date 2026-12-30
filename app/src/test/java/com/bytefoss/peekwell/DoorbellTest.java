package com.bytefoss.peekwell;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.Map;
import java.util.Random;

import org.junit.Test;

public class DoorbellTest {
    private static final int RATE = 8000;

    /** seconds of sound: a hum and some hiss, plus the given tones, each {hz, start s, length s, level}. */
    private static short[] sound(double seconds, double[]... tones) {
        Random random = new Random(1);
        short[] out = new short[(int) (seconds * RATE)];
        for (int i = 0; i < out.length; i++) {
            double t = i / (double) RATE;
            double v = 0.25 * Math.sin(2 * Math.PI * 120 * t) + 0.01 * random.nextGaussian();
            for (double[] tone : tones) {
                if (t >= tone[1] && t < tone[1] + tone[2]) {
                    double decay = Math.exp(-(t - tone[1]) * 2);
                    v += tone[3] * decay * Math.sin(2 * Math.PI * tone[0] * t);
                }
            }
            out[i] = (short) Math.max(-32768, Math.min(32767, v * 32767));
        }
        return out;
    }

    private static int rings(short[] samples) {
        ChimeDetector detector = new ChimeDetector();
        int rings = 0;
        // in camera-sized packets (40 ms)
        for (int i = 0; i < samples.length; i += 320) {
            int n = Math.min(320, samples.length - i);
            short[] packet = new short[n];
            System.arraycopy(samples, i, packet, 0, n);
            if (detector.feed(packet, n)) rings++;
        }
        return rings;
    }

    @Test
    public void hearsDingThenDong() {
        assertEquals(1, rings(sound(4, new double[] {1087, 1.0, 0.25, 0.05}, new double[] {693, 1.4, 1.2, 0.08})));
        // a quiet chime under a loud hum
        assertEquals(1, rings(sound(4, new double[] {1087, 1.0, 0.25, 0.02}, new double[] {693, 1.4, 1.2, 0.03})));
        // a chime a little off pitch
        assertEquals(1, rings(sound(4, new double[] {1097, 1.0, 0.25, 0.05}, new double[] {685, 1.4, 1.2, 0.08})));
        // a ding that rings on well into the dong, as a chime's bar or a porch's echo can
        assertEquals(1, rings(sound(4, new double[] {1087, 1.0, 1.2, 0.08}, new double[] {693, 1.25, 1.2, 0.08})));
        // pressed twice, 5 s apart
        assertEquals(2, rings(sound(9, new double[] {1087, 1.0, 0.25, 0.05}, new double[] {693, 1.4, 1.2, 0.08},
                new double[] {1087, 6.0, 0.25, 0.05}, new double[] {693, 6.4, 1.2, 0.08})));
    }

    @Test
    public void ignoresWhatIsntTheChime() {
        assertEquals(0, rings(sound(4))); // hum and hiss
        assertEquals(0, rings(sound(4, new double[] {1087, 1.0, 0.5, 0.05}))); // ding alone
        assertEquals(0, rings(sound(4, new double[] {693, 1.0, 1.2, 0.08}))); // dong alone
        assertEquals(0, rings(sound(4, new double[] {693, 1.0, 0.4, 0.08}, new double[] {1087, 1.5, 0.4, 0.05}))); // the wrong way round
        assertEquals(0, rings(sound(5, new double[] {1087, 1.0, 0.25, 0.05}, new double[] {693, 3.0, 1.2, 0.08}))); // too far apart
        assertEquals(0, rings(sound(4, new double[] {900, 1.0, 0.25, 0.05}, new double[] {500, 1.4, 1.2, 0.08}))); // another chime
    }

    /**
     * A real recording, as 8 kHz A-law (what a Tapo camera sends) in the file DOORBELL_SAMPLE names, with
     * DOORBELL_RINGS the number of rings in it. Skipped without it.
     */
    @Test
    public void hearsARecording() throws Exception {
        String path = System.getenv("DOORBELL_SAMPLE");
        assumeTrue(path != null && new File(path).exists());
        byte[] alaw = Files.readAllBytes(new File(path).toPath());
        short[] pcm = new short[alaw.length];
        for (int i = 0; i < alaw.length; i++) pcm[i] = ChimeDetector.decodeALaw(alaw[i] & 0xFF);
        // how clearly each note came through, for tuning: its share of the sound, the most over the recording
        ChimeDetector probe = new ChimeDetector();
        double ding = 0, dong = 0;
        for (int i = 0; i + 256 <= pcm.length; i += 256) {
            short[] frame = new short[256];
            System.arraycopy(pcm, i, frame, 0, 256);
            probe.feed(frame, 256);
            ding = Math.max(ding, probe.dingShare);
            dong = Math.max(dong, probe.dongShare);
        }
        System.out.printf("%s: ding share %.2f, dong share %.2f%n", path, ding, dong);
        String expected = System.getenv("DOORBELL_RINGS");
        assertEquals(expected == null ? 1 : Integer.parseInt(expected), rings(pcm));
    }

    @Test
    public void decodesG711() {
        assertEquals(8, ChimeDetector.decodeALaw(0xD5)); // A-law's smallest positive step
        assertEquals(-8, ChimeDetector.decodeALaw(0x55));
        assertEquals(32256, ChimeDetector.decodeALaw(0xAA)); // its largest
        assertEquals(0, ChimeDetector.decodeULaw(0xFF));
        assertEquals(-32124, ChimeDetector.decodeULaw(0x00));
        assertEquals(32124, ChimeDetector.decodeULaw(0x80));
    }

    @Test
    public void readsTheAudioTrack() {
        String tapo = "v=0\r\no=- 14665860 31787219 1 IN IP4 192.168.18.224\r\ns=Session streamed by \"TP-LINK RTSP Server\"\r\n"
                + "t=0 0\r\nm=video 0 RTP/AVP 96\r\nc=IN IP4 0.0.0.0\r\nb=AS:4096\r\na=range:npt=0-\r\na=control:track1\r\n"
                + "a=rtpmap:96 H264/90000\r\nm=audio 0 RTP/AVP 8\r\na=rtpmap:8 PCMA/8000\r\na=control:track2\r\n";
        RtspAudio.AudioTrack track = RtspAudio.findAudioTrack(tapo);
        assertNotNull(track);
        assertEquals("PCMA", track.getEncoding());
        assertEquals("track2", track.getControl());
        assertEquals("PCMU", RtspAudio.findAudioTrack("m=audio 0 RTP/AVP 0\r\na=control:a\r\n").getEncoding());
        assertEquals("MPEG4-GENERIC", RtspAudio.findAudioTrack("m=audio 0 RTP/AVP 97\r\na=rtpmap:97 mpeg4-generic/16000/1\r\n").getEncoding());
        assertNull(RtspAudio.findAudioTrack("m=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\n"));

        assertEquals("rtsp://h/stream2/track2", RtspAudio.joinControl("rtsp://h/stream2/", "track2"));
        assertEquals("rtsp://h/x/trackID=1", RtspAudio.joinControl("rtsp://h/stream2/", "rtsp://h/x/trackID=1"));
        assertEquals("rtsp://h/stream2", RtspAudio.joinControl("rtsp://h/stream2/", "*"));
    }

    @Test
    public void findsTheRtpPayload() {
        byte[] plain = new byte[20];
        plain[0] = (byte) 0x80;
        assertEquals(Integer.valueOf(12), RtspAudio.rtpPayloadStart(plain));
        byte[] withCsrcAndExtension = new byte[40];
        withCsrcAndExtension[0] = (byte) 0x91; // version 2, an extension, one CSRC
        withCsrcAndExtension[16 + 3] = 2;      // extension of two words
        assertEquals(Integer.valueOf(12 + 4 + 4 + 8), RtspAudio.rtpPayloadStart(withCsrcAndExtension));
        assertNull(RtspAudio.rtpPayloadStart(new byte[4]));
        byte[] padded = new byte[30];
        padded[0] = (byte) 0xA0; // version 2, padding
        padded[29] = 4;          // the last 4 bytes are padding
        assertEquals(Integer.valueOf(12), RtspAudio.rtpPayloadStart(padded));
        assertEquals(26, RtspAudio.rtpPayloadEnd(padded));
        assertEquals(20, RtspAudio.rtpPayloadEnd(plain));
    }

    @Test
    public void signsInWithDigest() {
        // RFC 2617's own example, which uses qop=auth
        Map<String, String> challenge = RtspAudio.parseChallenge(
                "Digest realm=\"testrealm@host.com\", qop=\"auth,auth-int\", nonce=\"dcd98b7102dd2f0e8b11d0f600bfb0c093\", "
                        + "opaque=\"5ccc069c403ebaf9f0171e9517f40e41\"");
        assertEquals("testrealm@host.com", challenge.get("realm"));
        String header = RtspAudio.buildDigest("Mufasa", "Circle Of Life", "GET", "/dir/index.html", challenge, 1);
        assertTrue(header.startsWith("Digest username=\"Mufasa\""));
        assertTrue(header.contains("qop=auth, nc=00000001"));
        assertTrue(header.contains("opaque=\"5ccc069c403ebaf9f0171e9517f40e41\""));
        // without qop the response is MD5(HA1:nonce:HA2)
        Map<String, String> plain = RtspAudio.parseChallenge("Digest realm=\"r\", nonce=\"n\"");
        String noQop = RtspAudio.buildDigest("u", "p", "DESCRIBE", "rtsp://h/s", plain, 1);
        assertFalse(noQop.contains("qop"));
        assertTrue(noQop.contains("response=\""));
        assertFalse(noQop.contains("algorithm")); // not named in the challenge: left out
        String named = RtspAudio.buildDigest("u", "p", "DESCRIBE", "rtsp://h/s",
                RtspAudio.parseChallenge("Digest realm=\"r\", nonce=\"n\", algorithm=\"MD5\""), 1);
        assertTrue(named.endsWith(", algorithm=MD5")); // a token, unquoted
    }
}
