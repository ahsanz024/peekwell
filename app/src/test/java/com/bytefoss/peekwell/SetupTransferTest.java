package com.bytefoss.peekwell;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import kotlin.Pair;

/** Send setup / Get setup: what's sent, how it's merged, and that only the device whose code matched can read it. */
public class SetupTransferTest {
    private static final String FRONT = "{\"name\":\"Front door\",\"host\":\"192.168.18.224:2020\",\"user\":\"admin\",\"pass\":\"secret1\",\"device_id\":\"aa\"}";
    private static final String DRIVEWAY = "{\"name\":\"Driveway\",\"host\":\"192.168.18.225:2020\",\"user\":\"admin\",\"pass\":\"secret2\",\"device_id\":\"bb\"}";
    private static final String GARDEN = "{\"name\":\"Garden\",\"host\":\"192.168.18.226\",\"user\":\"admin\",\"pass\":\"secret3\",\"device_id\":\"\"}";

    private static Map<String, Object> oldDevice() {
        Map<String, Object> prefs = new HashMap<>();
        prefs.put("cams", "[" + FRONT + "," + DRIVEWAY + "]");
        prefs.put("alerts", true);
        prefs.put("cycle_seconds", 3);
        prefs.put("kinds_off", new HashSet<>(Arrays.asList("Motion", "Vehicle")));
        prefs.put("screen_inset", 4); // its own TV's overscan
        prefs.put("paused_until", 123L);
        return prefs;
    }

    @Test
    public void exportKeepsTypesAndLeavesThisDevicesOwn() throws IOException {
        SetupTransfer.Setup setup = SetupTransfer.readSetup(SetupTransfer.exportSetup(oldDevice(), "Living Room TV"));
        assertEquals("Living Room TV", setup.getFromName());
        assertFalse(setup.getSettings().containsKey("alerts")); // each device alerts or not on its own
        assertEquals(3, setup.getSettings().get("cycle_seconds"));
        assertEquals(new HashSet<>(Arrays.asList("Motion", "Vehicle")), setup.getSettings().get("kinds_off"));
        assertFalse(setup.getSettings().containsKey("screen_inset"));
        assertFalse(setup.getSettings().containsKey("paused_until"));
        assertEquals(Arrays.asList("Front door", "Driveway"), setup.getCameraNames());
    }

    @Test
    public void replaceCopiesEverythingButKeepsTheScreenFit() throws Exception {
        SetupTransfer.Setup setup = SetupTransfer.readSetup(SetupTransfer.exportSetup(oldDevice(), "TV"));
        Map<String, Object> here = new HashMap<>();
        here.put("cams", "[" + GARDEN + "]");
        here.put("cycle_seconds", 5);
        here.put("screen_inset", 7);
        here.put("show_label", false);
        Map<String, Object> merged = SetupTransfer.mergeSettings(here, setup, true);
        assertEquals(7, merged.get("screen_inset"));
        assertEquals(3, merged.get("cycle_seconds"));
        assertFalse(merged.containsKey("show_label")); // a copy: what the old device never set isn't kept
        assertEquals(2, new JSONArray((String) merged.get("cams")).length());
    }

    @Test
    public void addKeepsThisDeviceAndSkipsCamerasItHas() throws Exception {
        SetupTransfer.Setup setup = SetupTransfer.readSetup(SetupTransfer.exportSetup(oldDevice(), "TV"));
        Map<String, Object> here = new HashMap<>();
        // Front door already here on another port; Garden only here
        here.put("cams", "[" + FRONT.replace(":2020", "") + "," + GARDEN + "]");
        here.put("cycle_seconds", 5);
        Map<String, Object> merged = SetupTransfer.mergeSettings(here, setup, false);
        assertEquals(5, merged.get("cycle_seconds"));
        JSONArray cams = new JSONArray((String) merged.get("cams"));
        assertEquals(3, cams.length());
        assertEquals("Garden", cams.getJSONObject(1).getString("name"));
        assertEquals("Driveway", cams.getJSONObject(2).getString("name"));
        // the same camera at a new address, known by its device ID, isn't added twice
        String moved = "[" + DRIVEWAY.replace("192.168.18.225", "192.168.18.230") + "]";
        assertEquals(3, new JSONArray(SetupTransfer.addCameras(cams.toString(), moved)).length());
    }

    @Test
    public void newerSetupOrNotASetupIsRefused() {
        for (String json : new String[]{"{\"version\":2,\"settings\":{}}", "not json", "{\"version\":1}"}) {
            try {
                SetupTransfer.readSetup(json);
                fail(json);
            } catch (IOException expected) {
                // refused
            }
        }
    }

    @Test
    public void bothSidesShowTheSameCodeAndShareAKey() throws GeneralSecurityException {
        SetupTransfer.Handshake sender = new SetupTransfer.Handshake();
        SetupTransfer.Handshake receiver = new SetupTransfer.Handshake();
        SetupTransfer.Session atSender = sender.agree(receiver.getPublicKey(), true);
        SetupTransfer.Session atReceiver = receiver.agree(sender.getPublicKey(), false);
        assertEquals(atSender.getCode(), atReceiver.getCode());
        assertEquals(6, atSender.getCode().length());
        byte[] plain = "the logins".getBytes();
        assertArrayEquals(plain, atReceiver.open(atSender.seal(plain)));
    }

    @Test
    public void someoneInTheMiddleShowsADifferentCodeAndCantRead() throws GeneralSecurityException {
        SetupTransfer.Handshake sender = new SetupTransfer.Handshake();
        SetupTransfer.Handshake receiver = new SetupTransfer.Handshake();
        SetupTransfer.Handshake middle = new SetupTransfer.Handshake();
        // the sender talks to the one in the middle, who talks to the receiver
        SetupTransfer.Session atSender = sender.agree(middle.getPublicKey(), true);
        SetupTransfer.Session atReceiver = receiver.agree(middle.getPublicKey(), false);
        assertNotEquals(atSender.getCode(), atReceiver.getCode());
        try {
            atReceiver.open(atSender.seal("the logins".getBytes()));
            fail("opened with another key");
        } catch (GeneralSecurityException expected) {
            // refused
        }
    }

    @Test
    public void aChangedSetupIsRefused() throws GeneralSecurityException {
        SetupTransfer.Handshake sender = new SetupTransfer.Handshake();
        SetupTransfer.Handshake receiver = new SetupTransfer.Handshake();
        SetupTransfer.Session atSender = sender.agree(receiver.getPublicKey(), true);
        SetupTransfer.Session atReceiver = receiver.agree(sender.getPublicKey(), false);
        byte[] sealed = atSender.seal("the logins".getBytes());
        sealed[sealed.length - 1] ^= 1;
        try {
            atReceiver.open(sealed);
            fail("opened a changed setup");
        } catch (GeneralSecurityException expected) {
            // refused
        }
    }

    @Test
    public void aHugeFrameIsRefused() {
        byte[] size = {0x7f, 0, 0, 0};
        try {
            SetupTransfer.readFrame(new DataInputStream(new ByteArrayInputStream(size)));
            fail("read a 2 GB frame");
        } catch (IOException expected) {
            // refused
        }
    }

    @Test
    public void sendsOverTheNetwork() throws Exception {
        String setupJson = SetupTransfer.exportSetup(oldDevice(), "Living Room TV");
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Object[]> received = CompletableFuture.supplyAsync(() -> {
                try (Socket socket = server.accept()) {
                    Pair<SetupTransfer.Session, String> started = SetupTransfer.startReceiving(socket, "Bedroom TV");
                    SetupTransfer.Setup setup = SetupTransfer.receiveSetup(socket, started.getFirst());
                    return new Object[]{started.getFirst().getCode(), started.getSecond(), setup};
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                Pair<SetupTransfer.Session, String> started = SetupTransfer.startSending(socket, "Living Room TV");
                assertEquals("Bedroom TV", started.getSecond());
                SetupTransfer.sendSetup(socket, started.getFirst(), setupJson);
                Object[] result = received.get(10, TimeUnit.SECONDS);
                assertEquals(started.getFirst().getCode(), result[0]);
                assertEquals("Living Room TV", result[1]);
                SetupTransfer.Setup setup = (SetupTransfer.Setup) result[2];
                assertEquals(Arrays.asList("Front door", "Driveway"), setup.getCameraNames());
                assertTrue(((String) setup.getSettings().get("cams")).contains("secret2"));
            }
        }
    }

    @Test
    public void namesAreAnnouncedPlain() {
        // Android 14 never announced "Abu's Room TV" on the network
        assertEquals("Abus Room TV", SetupNetwork.plainName("Abu's Room TV", "Chromecast"));
        assertEquals("Ahsans S23", SetupNetwork.plainName("Ahsan’s S23+", "SM-S916B"));
        assertEquals("SM-S916B", SetupNetwork.plainName("غرفة", "SM-S916B"));
        assertEquals("Peekwell", SetupNetwork.plainName("", "!!"));
        assertEquals(40, SetupNetwork.plainName("A very long name for a television in the living room", "x").length());
    }

    @Test
    public void codeShowsInTwoHalves() {
        assertEquals("012 345", SetupTransfer.formatCode("012345"));
    }
}
