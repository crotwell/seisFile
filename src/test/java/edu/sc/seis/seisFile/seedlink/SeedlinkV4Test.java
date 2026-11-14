package edu.sc.seis.seisFile.seedlink;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;

import edu.sc.seis.seisFile.mseed3.MSeed3Record;

public class SeedlinkV4Test {

    static final String V4_HELLO = "SeedLink v4.0 (RingServer/2022.075) :: SLPROTO:3.1 SLPROTO:4.0 CAP EXTREPLY NSWILDCARD BATCH WS:13";

    static final String V3_HELLO = "SeedLink v3.1 (2010.074) :: SLPROTO:3.1 CAP EXTREPLY";

    // ---- pure functions

    @Test
    public void testParseSlproto() {
        assertEquals(Arrays.asList("3.1", "4.0"), SeedlinkReader.parseSlproto(V4_HELLO));
        assertEquals(Arrays.asList("3.1"), SeedlinkReader.parseSlproto(V3_HELLO));
        assertEquals(Arrays.asList("3.1", "4.1"), SeedlinkReader.parseSlproto("SeedLink v4.1 :: SLPROTO:3.1 SLPROTO:4.1"));
        // no capabilities at all, like old v3 servers
        assertTrue(SeedlinkReader.parseSlproto("SeedLink v3.0 (2004.1)").isEmpty());
    }

    @Test
    public void testToV4StreamPattern() {
        assertEquals("*_B_H_Z.D", SeedlinkReader.toV4StreamPattern("BHZ.D"));
        assertEquals("A_B_H_Z.D", SeedlinkReader.toV4StreamPattern("ABHZ.D"));
        assertEquals("00_B_H_Z.D", SeedlinkReader.toV4StreamPattern("00BHZ.D"));
        assertEquals("00_B_H_Z", SeedlinkReader.toV4StreamPattern("00BHZ"));
        // empty location as either spaces or dashes
        assertEquals("_B_H_Z.D", SeedlinkReader.toV4StreamPattern("  BHZ.D"));
        assertEquals("_B_H_Z", SeedlinkReader.toV4StreamPattern("--BHZ"));
        assertEquals("_?_?_?.D", SeedlinkReader.toV4StreamPattern("  ???.D"));
        assertEquals("??_?_?_?", SeedlinkReader.toV4StreamPattern("?????"));
        // already v4, or not convertible, are unchanged
        assertEquals("00_B_H_Z.D", SeedlinkReader.toV4StreamPattern("00_B_H_Z.D"));
        assertEquals("*.D", SeedlinkReader.toV4StreamPattern("*.D"));
        assertEquals("!00_B_H_Z", SeedlinkReader.toV4StreamPattern("!00_B_H_Z"));
    }

    @Test
    public void testSequence() {
        assertEquals("26", SeedlinkReader.seqToV4("00001A"));
        assertEquals("00001A", SeedlinkReader.seqToV3("26"));
        // v3 is 24 bit
        assertEquals("000000", SeedlinkReader.seqToV3("16777216"));
        assertEquals("27", SeedlinkReader.nextSeqV4("26"));
        assertEquals("18446744073709551615", SeedlinkReader.nextSeqV4("18446744073709551614"));
        // v3 unchanged
        assertEquals("00001B", SeedlinkReader.nextSeq("00001A"));
        assertEquals("00001B", SeedlinkReader.nextSeq("00001A", false));
        assertEquals("27", SeedlinkReader.nextSeq("26", true));
    }

    @Test
    public void testConvertCommand() {
        assertEquals("STATION IU_ANMO", SeedlinkReader.convertCommand("STATION ANMO IU", 3, 4));
        assertEquals("STATION ANMO IU", SeedlinkReader.convertCommand("STATION IU_ANMO", 4, 3));
        assertEquals("SELECT 00_B_H_Z.D", SeedlinkReader.convertCommand("SELECT 00BHZ.D", 3, 4));
        assertEquals("SELECT _B_H_Z.D", SeedlinkReader.convertCommand("SELECT   BHZ.D", 3, 4));
        assertEquals("SELECT 00BHZ.D", SeedlinkReader.convertCommand("SELECT 00_B_H_Z.D", 4, 3));
        assertEquals("SELECT   BHZ.D", SeedlinkReader.convertCommand("SELECT _B_H_Z.D", 4, 3));
        assertEquals("SELECT BHZ.D", SeedlinkReader.convertCommand("SELECT *_B_H_Z.D", 4, 3));
        assertEquals("DATA", SeedlinkReader.convertCommand("DATA", 3, 4));
        assertEquals("DATA 16", SeedlinkReader.convertCommand("DATA 000010", 3, 4));
        assertEquals("DATA 00001A", SeedlinkReader.convertCommand("DATA 26", 4, 3));
        assertEquals("DATA ALL 2024-02-29T13:47:59.000Z",
                     SeedlinkReader.convertCommand("TIME 2024,02,29,13,47,59 ", 3, 4));
        assertEquals("DATA ALL 2024-02-29T13:47:59.000Z 2024-02-29T14:00:00.000Z",
                     SeedlinkReader.convertCommand("TIME 2024,02,29,13,47,59 2024,02,29,14,00,00", 3, 4));
        assertEquals("TIME 2024,02,29,13,47,59", SeedlinkReader.convertCommand("DATA ALL 2024-02-29T13:47:59.000Z", 4, 3));
        // same protocol is left alone
        assertEquals("STATION ANMO IU", SeedlinkReader.convertCommand("STATION ANMO IU", 3, 3));
    }

    @Test
    public void testReadV4Packet() throws Exception {
        MSeed3Record rec = referenceRecord();
        byte[] ms3 = rec.toByteArray();
        byte[] jsonBytes = "{\"software\":\"test\"}".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write(v4Packet('3', 'D', 5, "IU_ANMO", ms3));
        bos.write(v4Packet('J', 'I', 0, "", jsonBytes));
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bos.toByteArray()));

        SeedlinkPacket p = SeedlinkPacket.readV4(in);
        assertTrue(p.isV4());
        assertEquals('3', p.getFormat());
        assertEquals('D', p.getSubformat());
        assertEquals("IU_ANMO", p.getStationId());
        assertEquals("5", p.getSeqNum());
        assertEquals(5L, p.getSeqNumLong());
        assertTrue(p.isMiniSeed3());
        assertFalse(p.isMiniSeed());
        assertFalse(p.isInfoPacket());
        assertEquals(rec.getSourceIdStr(), p.getMiniSeed3().getSourceIdStr());
        assertEquals(rec.getNumSamples(), p.getMiniSeed3().getNumSamples());
        assertEquals(ms3.length, p.getMseedBytes().length);

        SeedlinkPacket info = SeedlinkPacket.readV4(in);
        assertTrue(info.isInfoPacket());
        assertTrue(info.isInfoTerminationPacket());
        assertFalse(info.isInfoContinuesPacket());
        assertFalse(info.isErrorPacket());
        assertEquals("", info.getStationId());
    }

    @Test
    public void testReadV4BadSignature() {
        byte[] bad = v4Packet('3', 'D', 1, "IU_ANMO", new byte[4]);
        bad[0] = 'X';
        assertThrows(SeedlinkException.class,
                     () -> SeedlinkPacket.readV4(new DataInputStream(new ByteArrayInputStream(bad))));
    }

    @Test
    public void testV3PacketUnchanged() throws Exception {
        SeedlinkPacket p = new SeedlinkPacket(v3Packet("00001A", new byte[512]));
        assertFalse(p.isV4());
        assertEquals("00001A", p.getSeqNum());
        assertEquals(26L, p.getSeqNumLong());
        assertNull(p.getStationId());
        assertTrue(p.isMiniSeed());
        assertFalse(p.isInfoPacket());
        SeedlinkPacket info = new SeedlinkPacket(v3Packet("INFO *", new byte[512]));
        assertTrue(info.isInfoContinuesPacket());
        assertFalse(info.isInfoTerminationPacket());
        assertEquals(-1L, info.getSeqNumLong());
    }

    @Test
    public void testStateJson() {
        List<String> cmds = new ArrayList<>(Arrays.asList("STATION IU_ANMO", "DATA"));
        SeedlinkState v4 = new SeedlinkState("host", 18000, cmds);
        v4.setProtocolVersion(4);
        v4.put("IU", "ANMO", "26");
        JSONObject json = v4.exportToJson();
        assertEquals(4, json.getInt("protocol"));
        SeedlinkState back = SeedlinkState.importFromJson(json);
        assertTrue(back.isV4());
        assertEquals("26", back.getForStation("IU", "ANMO"));
        assertEquals("26", back.getGlobalLastSequence());
        assertEquals(cmds, back.getCommandList());

        // v3 export is unchanged, no new field, and old files import as v3
        SeedlinkState v3 = new SeedlinkState("host", 18000, new ArrayList<>(Arrays.asList("STATION ANMO IU")));
        v3.put("IU", "ANMO", "00001A");
        JSONObject v3Json = v3.exportToJson();
        assertFalse(v3Json.has("protocol"));
        SeedlinkState v3Back = SeedlinkState.importFromJson(v3Json);
        assertFalse(v3Back.isV4());
        assertEquals(3, v3Back.getProtocolVersion());
    }

    @Test
    public void testStateUpdateV4() throws Exception {
        SeedlinkState state = new SeedlinkState("host", 18000, new ArrayList<>());
        state.setProtocolVersion(4);
        state.update(new SeedlinkPacket('3', 'D', 5, "IU_ANMO", new byte[0]));
        assertEquals("5", state.getForStation("IU", "ANMO"));
    }

    // ---- against a fake server

    @Test
    public void testAutoUpgrade() throws Exception {
        byte[] ms3 = referenceRecord().toByteArray();
        byte[] packets = concat(v4Packet('3', 'D', 7, "IU_ANMO", ms3), v4Packet('3', 'D', 8, "IU_ANMO", ms3));
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", packets))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 5, false);
            try {
                assertTrue(reader.isV4());
                assertTrue(reader.getState().isV4());
                reader.selectData("IU", "ANMO", Arrays.asList("00BHZ"));
                reader.endHandshake();
                assertTrue(reader.hasNext());
                SeedlinkPacket p1 = reader.readPacket();
                SeedlinkPacket p2 = reader.readPacket();
                assertEquals("7", p1.getSeqNum());
                assertEquals("8", p2.getSeqNum());
                assertTrue(p1.isMiniSeed3());
                assertEquals(referenceRecord().getSourceIdStr(), p1.getMiniSeed3().getSourceIdStr());
                assertEquals("8", reader.getState().getGlobalLastSequence());
            } finally {
                reader.close();
            }
            List<String> got = server.commands();
            assertEquals("HELLO", got.get(0));
            assertEquals("SLPROTO 4.0", got.get(1));
            assertTrue(got.get(2).startsWith("USERAGENT SeisFile/"), got.get(2));
            assertEquals(Arrays.asList("STATION IU_ANMO", "SELECT 00_B_H_Z.D", "DATA", "END"), got.subList(3, 7));
        }
    }

    @Test
    public void testHelloSentOnceAndCached() throws Exception {
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 5, false);
            try {
                String[] cached = reader.sendHello(true);
                assertEquals(V4_HELLO, cached[0]);
                assertEquals(V4_HELLO, reader.getHelloLines()[0]);
            } finally {
                reader.close();
            }
            assertEquals(1, server.commands().stream().filter(c -> c.equals("HELLO")).count());
        }
    }

    @Test
    public void testV4TimeWindow() throws Exception {
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 5, false);
            try {
                Instant start = Instant.parse("2024-02-29T13:47:59Z");
                Instant end = Instant.parse("2024-02-29T14:00:00.5Z");
                reader.selectTime("IU", "ANMO", Arrays.asList("  BHZ"), start, end);
                reader.selectTime("IU", "COLA", Arrays.asList("  BHZ"), start);
                reader.selectData("IU", "TUC", Arrays.asList("  BHZ"), start);
                reader.sendSelect("");
            } finally {
                reader.close();
            }
            List<String> got = server.commands();
            assertTrue(got.contains("SELECT _B_H_Z.D"), got.toString());
            assertTrue(got.contains("DATA ALL 2024-02-29T13:47:59.000Z 2024-02-29T14:00:00.500Z"), got.toString());
            assertTrue(got.contains("DATA ALL 2024-02-29T13:47:59.000Z"), got.toString());
            assertTrue(got.contains("SELECT *.D"), got.toString());
            assertFalse(got.stream().anyMatch(c -> c.startsWith("TIME")), got.toString());
        }
    }

    @Test
    public void testV4Info() throws Exception {
        String json = "{\"software\":\"RingServer\",\"organization\":\"Test\"}";
        Function<String, byte[]> base = responder(V4_HELLO, "OK", null);
        try (FakeServer server = new FakeServer(cmd -> cmd.startsWith("INFO")
                ? v4Packet('J', 'I', 0, "", json.getBytes(StandardCharsets.UTF_8))
                : base.apply(cmd))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 5, false);
            try {
                String info = reader.getInfoString(SeedlinkReader.INFO_ID);
                assertEquals("RingServer", new JSONObject(info).getString("software"));
                assertEquals(json, reader.getInfoString(SeedlinkReader.INFO_ID, false));
            } finally {
                reader.close();
            }
        }
    }

    @Test
    public void testV4InfoError() throws Exception {
        Function<String, byte[]> base = responder(V4_HELLO, "OK", null);
        try (FakeServer server = new FakeServer(cmd -> cmd.startsWith("INFO")
                ? v4Packet('J', 'E', 0, "", "{\"error\":{\"code\":\"ARGUMENTS\"}}".getBytes(StandardCharsets.UTF_8))
                : base.apply(cmd))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 5, false);
            try {
                assertThrows(SeedlinkException.class, () -> reader.getInfoString("GAPS"));
            } finally {
                reader.close();
            }
        }
    }

    @Test
    public void testV3ServerStaysV3() throws Exception {
        byte[] packets = concat(v3Packet("000001", new byte[512]), v3Packet("000002", new byte[512]));
        try (FakeServer server = new FakeServer(responder(V3_HELLO, "ERROR UNSUPPORTED", packets))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 5, false);
            try {
                assertFalse(reader.isV4());
                reader.selectData("IU", "ANMO", Arrays.asList("00BHZ"));
                reader.endHandshake();
                SeedlinkPacket p = reader.readPacket();
                assertFalse(p.isV4());
                assertEquals("000001", p.getSeqNum());
                assertEquals("000001", reader.getState().getGlobalLastSequence());
            } finally {
                reader.close();
            }
            // exactly one HELLO, then the same commands as before
            assertEquals(Arrays.asList("HELLO", "STATION ANMO IU", "SELECT 00BHZ.D", "DATA", "END"),
                         server.commands().subList(0, 5));
        }
    }

    @Test
    public void testAutoUpgradeOffSendsNothingExtra() throws Exception {
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 5, false, 5, false);
            try {
                assertFalse(reader.isV4());
                reader.selectData("IU", "ANMO", Arrays.asList("00BHZ"));
            } finally {
                reader.close();
            }
            assertEquals(Arrays.asList("STATION ANMO IU", "SELECT 00BHZ.D", "DATA"),
                         server.commands().subList(0, 3));
            assertTrue(server.commands().stream().noneMatch(c -> c.equals("HELLO") || c.startsWith("SLPROTO")));
        }
    }

    @Test
    public void testSlprotoErrorIsFatal() throws Exception {
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "ERROR UNSUPPORTED no thanks", null))) {
            IOException e = assertThrows(IOException.class,
                                         () -> new SeedlinkReader("localhost", server.port(), 5, false));
            assertTrue(e.getMessage().contains("ERROR UNSUPPORTED"), e.getMessage());
        }
    }

    @Test
    public void testNotSeedLinkIsRejected() throws Exception {
        try (FakeServer server = new FakeServer(responder("Something else entirely", "OK", null))) {
            IOException e = assertThrows(IOException.class,
                                         () -> new SeedlinkReader("localhost", server.port(), 5, false));
            assertTrue(e.getMessage().contains("Unrecognized server identification"), e.getMessage());
        }
    }

    @Test
    public void testResumeV3StateOnV4Server() throws Exception {
        List<String> cmds = new ArrayList<>(Arrays.asList("STATION ANMO IU", "SELECT 00BHZ.D", "DATA"));
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.put("IU", "ANMO", "000010");
            SeedlinkReader reader = SeedlinkReader.resume(state, false);
            try {
                assertTrue(reader.isV4());
                assertTrue(state.isV4());
                assertEquals("16", state.getForStation("IU", "ANMO"));
            } finally {
                reader.close();
            }
            // hex 10 is 16, next is 17, in decimal, and the commands are now v4
            assertEquals(Arrays.asList("HELLO", "SLPROTO 4.0"), server.commands().subList(0, 2));
            assertEquals(Arrays.asList("STATION IU_ANMO", "SELECT 00_B_H_Z.D", "DATA 17"),
                         server.commands().subList(3, 6));
        }
    }

    @Test
    public void testResumeV4StateOnV3Server() throws Exception {
        List<String> cmds = new ArrayList<>(Arrays.asList("STATION IU_ANMO", "SELECT 00_B_H_Z.D", "DATA"));
        try (FakeServer server = new FakeServer(responder(V3_HELLO, "ERROR UNSUPPORTED", null))) {
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.setProtocolVersion(4);
            state.put("IU", "ANMO", "26");
            SeedlinkReader reader = SeedlinkReader.resume(state, false);
            try {
                assertFalse(reader.isV4());
                assertFalse(state.isV4());
            } finally {
                reader.close();
            }
            assertEquals(Arrays.asList("HELLO", "STATION ANMO IU", "SELECT 00BHZ.D", "DATA 00001B"),
                         server.commands().subList(0, 4));
        }
    }

    @Test
    public void testResumeGlobalSequenceV4() throws Exception {
        List<String> cmds = new ArrayList<>(Arrays.asList("STATION IU_ANMO", "SELECT 00_B_H_Z.D", "DATA"));
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.setProtocolVersion(4);
            state.updateGlobalSequence("99");
            SeedlinkReader reader = SeedlinkReader.resumeGlobalSequence(state, false);
            try {
                assertTrue(reader.isV4());
            } finally {
                reader.close();
            }
            assertTrue(server.commands().contains("DATA 100"), server.commands().toString());
        }
    }

    @Test
    public void testFragmentedReplies() throws Exception {
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null), true)) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 5, false);
            try {
                assertTrue(reader.isV4());
                assertEquals(V4_HELLO, reader.getHelloLines()[0]);
                assertEquals("Test organization", reader.getHelloLines()[1]);
                reader.sendStation("IU", "ANMO");
            } finally {
                reader.close();
            }
            List<String> got = server.commands();
            assertEquals(Arrays.asList("HELLO", "SLPROTO 4.0"), got.subList(0, 2));
            assertTrue(got.get(2).startsWith("USERAGENT SeisFile/"), got.get(2));
            assertEquals("STATION IU_ANMO", got.get(3));
        }
    }

    @Test
    public void testV3SequenceWraps() throws Exception {
        assertEquals("000000", SeedlinkReader.nextSeq("FFFFFF"));
        List<String> cmds = new ArrayList<>(Arrays.asList("STATION IU_ANMO", "SELECT 00_B_H_Z.D", "DATA"));
        try (FakeServer server = new FakeServer(responder(V3_HELLO, "ERROR UNSUPPORTED", null))) {
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.setProtocolVersion(4);
            state.put("IU", "ANMO", "16777215");
            SeedlinkReader.resume(state, false).close();
            assertTrue(server.commands().contains("DATA 000000"), server.commands().toString());
        }
    }

    @Test
    public void testResumeKeepsV4TimeWindow() throws Exception {
        String window = "2024-01-01T00:00:00.000Z 2024-01-01T01:00:00.000Z";
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            List<String> cmds = new ArrayList<>(Arrays.asList("STATION IU_ANMO", "SELECT 00_B_H_Z.D", "DATA ALL " + window));
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.setProtocolVersion(4);
            state.put("IU", "ANMO", "99");
            SeedlinkReader.resume(state, false).close();
            assertTrue(server.commands().contains("DATA 100 " + window), server.commands().toString());
        }
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            List<String> cmds = new ArrayList<>(Arrays.asList("STATION IU_ANMO", "SELECT 00_B_H_Z.D", "DATA ALL " + window));
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.setProtocolVersion(4);
            state.updateGlobalSequence("99");
            SeedlinkReader.resumeGlobalSequence(state, false).close();
            assertTrue(server.commands().contains("DATA 100 " + window), server.commands().toString());
        }
        // v3 is unchanged, a TIME window is replaced by the sequence
        assertEquals("DATA 00001B", SeedlinkReader.resumeDataCommand("TIME 2024,01,01,00,00,00", "00001B", false));
    }

    // ---- resume with STATION wildcards, stations tracked like libslink

    @Test
    public void testGlobMatch() {
        assertTrue(SeedlinkReader.globMatch("IU_ANMO", "IU_*"));
        assertTrue(SeedlinkReader.globMatch("IU_ANMO", "*_AN?O"));
        assertTrue(SeedlinkReader.globMatch("IU_ANMO", "IU_ANMO"));
        assertFalse(SeedlinkReader.globMatch("IU_ANMO", "II_*"));
        assertFalse(SeedlinkReader.globMatch("IU_ANMO", "IU_AN?"));
        // regex characters in the pattern are literal
        assertFalse(SeedlinkReader.globMatch("IU_AXMO", "IU_A.MO"));
    }

    @Test
    public void testResumeWildcardV4() throws Exception {
        List<String> cmds = new ArrayList<>(Arrays.asList("STATION IU_*", "SELECT *_B_H_Z.D", "DATA"));
        List<String> original = new ArrayList<>(cmds);
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.setProtocolVersion(4);
            state.put("IU", "COLA", "30");
            state.put("IU", "ANMO", "26");
            state.put("II", "PFO", "40"); // not matched by any STATION
            SeedlinkReader.resume(state, false).close();
            assertEquals(Arrays.asList("STATION IU_ANMO", "SELECT *_B_H_Z.D", "DATA 27",
                                       "STATION IU_COLA", "SELECT *_B_H_Z.D", "DATA 31",
                                       "STATION IU_*", "SELECT *_B_H_Z.D", "DATA", "BYE"),
                         server.commands().subList(3, 13));
            assertEquals(original, state.getCommandList());
        }
    }

    @Test
    public void testResumeWildcardV3() throws Exception {
        List<String> cmds = new ArrayList<>(Arrays.asList("STATION * IU", "SELECT BHZ.D", "DATA"));
        try (FakeServer server = new FakeServer(responder(V3_HELLO, "ERROR UNSUPPORTED", null))) {
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.put("IU", "ANMO", "00001A");
            SeedlinkReader.resume(state, false).close();
            assertEquals(Arrays.asList("HELLO", "STATION ANMO IU", "SELECT BHZ.D", "DATA 00001B",
                                       "STATION * IU", "SELECT BHZ.D", "DATA", "BYE"),
                         server.commands());
        }
    }

    @Test
    public void testResumeWildcardWithExplicitStation() throws Exception {
        List<String> cmds = new ArrayList<>(Arrays.asList("STATION IU_*", "DATA",
                                                          "STATION IU_ANMO", "SELECT 00_B_H_Z.D", "DATA"));
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.setProtocolVersion(4);
            state.put("IU", "ANMO", "26");
            state.put("IU", "COLA", "30");
            SeedlinkReader.resume(state, false).close();
            // explicit first, then tracked without SELECT as the wildcard selects all, then the wildcard
            assertEquals(Arrays.asList("STATION IU_ANMO", "SELECT 00_B_H_Z.D", "DATA 27",
                                       "STATION IU_COLA", "DATA 31",
                                       "STATION IU_*", "DATA", "BYE"),
                         server.commands().subList(3, 11));
        }
    }

    @Test
    public void testResumeWildcardSelectorsCombined() throws Exception {
        List<String> cmds = new ArrayList<>(Arrays.asList("STATION IU_*", "SELECT *_B_H_Z.D", "DATA",
                                                          "STATION *_ANMO", "SELECT *_B_H_Z.D", "SELECT *_L_H_Z.D", "DATA"));
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.setProtocolVersion(4);
            state.put("IU", "ANMO", "26");
            SeedlinkReader.resume(state, false).close();
            assertEquals(Arrays.asList("STATION IU_ANMO", "SELECT *_B_H_Z.D", "SELECT *_L_H_Z.D", "DATA 27"),
                         server.commands().subList(3, 7));
        }
    }

    @Test
    public void testResumeWildcardNegatedNotTracked() throws Exception {
        List<String> cmds = new ArrayList<>(Arrays.asList("STATION IU_*", "SELECT !*_L_H_Z.D", "DATA",
                                                          "STATION *_ANMO", "SELECT *_B_H_Z.D", "DATA"));
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.setProtocolVersion(4);
            state.put("IU", "ANMO", "26");
            SeedlinkReader.resume(state, false).close();
            assertEquals(Arrays.asList("STATION IU_*", "SELECT !*_L_H_Z.D", "DATA",
                                       "STATION *_ANMO", "SELECT *_B_H_Z.D", "DATA", "BYE"),
                         server.commands().subList(3, 10));
        }
    }

    @Test
    public void testResumeWildcardKeepsV4TimeWindow() throws Exception {
        String window = "2024-01-01T00:00:00.000Z 2024-01-01T01:00:00.000Z";
        List<String> cmds = new ArrayList<>(Arrays.asList("STATION IU_*", "DATA ALL " + window));
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.setProtocolVersion(4);
            state.put("IU", "ANMO", "26");
            SeedlinkReader.resume(state, false).close();
            assertTrue(server.commands().contains("DATA 27 " + window), server.commands().toString());
        }
    }

    @Test
    public void testResumeWildcardStationGoneV4() throws Exception {
        List<String> cmds = new ArrayList<>(Arrays.asList("STATION IU_*", "SELECT *_B_H_Z.D", "DATA"));
        try (FakeServer server = new FakeServer(deferringResponder(V4_HELLO,
                cmd -> cmd.equals("STATION IU_GONE") || cmd.equals("DATA 27") ? "ERROR ARGUMENTS no such station" : "OK",
                null))) {
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.setProtocolVersion(4);
            state.put("IU", "GONE", "26");
            SeedlinkReader reader = SeedlinkReader.resume(state, false);
            try {
                reader.endHandshake(); // errors for the tracked station are not thrown
            } finally {
                reader.close();
            }
        }
    }

    @Test
    public void testResumeWildcardStationGoneV3() throws Exception {
        List<String> cmds = new ArrayList<>(Arrays.asList("STATION * IU", "SELECT BHZ.D", "DATA"));
        try (FakeServer server = new FakeServer(responder(V3_HELLO, "ERROR UNSUPPORTED", null,
                cmd -> cmd.equals("STATION GONE IU") ? "ERROR" : null))) {
            SeedlinkState state = new SeedlinkState("localhost", server.port(), cmds);
            state.put("IU", "GONE", "00001A");
            SeedlinkReader.resume(state, false).close();
            // the rest of the tracked station is skipped
            assertEquals(Arrays.asList("HELLO", "STATION GONE IU", "STATION * IU", "SELECT BHZ.D", "DATA", "BYE"),
                         server.commands());
        }
    }

    @Test
    public void testV4ErrorAfterEnd() throws Exception {
        byte[] error = "ERROR UNEXPECTED no stations\r\n".getBytes(StandardCharsets.US_ASCII);
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", error))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 5, false);
            try {
                reader.endHandshake();
                IOException e = assertThrows(IOException.class, () -> reader.hasNext());
                assertTrue(e.getMessage().contains("UNEXPECTED no stations"), e.getMessage());
            } finally {
                reader.close();
            }
        }
    }

    @Test
    public void testV4JsonPredicates() {
        SeedlinkPacket info = new SeedlinkPacket('J', 'I', 0, "", new byte[0]);
        SeedlinkPacket error = new SeedlinkPacket('J', 'E', 0, "", new byte[0]);
        SeedlinkPacket data = new SeedlinkPacket('J', 'D', 5, "IU_ANMO", new byte[0]);
        assertTrue(info.isInfoPacket());
        assertFalse(info.isErrorPacket());
        assertTrue(error.isInfoPacket());
        assertTrue(error.isErrorPacket());
        assertFalse(data.isInfoPacket());
        assertFalse(data.isInfoTerminationPacket());
    }

    @Test
    public void testPipelinedHandshake() throws Exception {
        byte[] packets = v4Packet('3', 'D', 7, "IU_ANMO", referenceRecord().toByteArray());
        // a server that holds every reply until END deadlocks a client that waits for each OK
        try (FakeServer server = new FakeServer(deferringResponder(V4_HELLO, cmd -> "OK", packets))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 2, false);
            try {
                assertTrue(reader.isV4());
                assertTrue(reader.isPipelining());
                reader.selectData("IU", "ANMO", Arrays.asList("00BHZ"));
                reader.selectData("IU", "COLA", Arrays.asList("00BHZ", "00BHN"));
                reader.endHandshake();
                assertTrue(reader.hasNext());
                assertEquals("7", reader.readPacket().getSeqNum());
            } finally {
                reader.close();
            }
            List<String> got = server.commands();
            assertEquals(Arrays.asList("STATION IU_ANMO", "SELECT 00_B_H_Z.D", "DATA",
                                       "STATION IU_COLA", "SELECT 00_B_H_Z.D", "SELECT 00_B_H_N.D", "DATA", "END"),
                         got.subList(3, 11));
        }
    }

    @Test
    public void testPipelinedErrorAtEndHandshake() throws Exception {
        try (FakeServer server = new FakeServer(deferringResponder(V4_HELLO,
                cmd -> cmd.equals("SELECT 00_B_H_N.D") ? "ERROR ARGUMENTS bad selector" : "OK", null))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 2, false);
            try {
                reader.sendStation("IU", "ANMO");
                reader.sendSelect("00BHZ");
                reader.sendSelect("00BHN"); // not thrown here
                reader.sendData();
                IOException e = assertThrows(IOException.class, () -> reader.endHandshake());
                assertTrue(e.getMessage().contains("SELECT 00_B_H_N.D"), e.getMessage());
                assertTrue(e.getMessage().contains("ERROR ARGUMENTS bad selector"), e.getMessage());
                // the rejected command is not replayed by reconnect or resume
                assertEquals(Arrays.asList("STATION IU_ANMO", "SELECT 00_B_H_Z.D", "DATA"),
                             reader.getState().getCommandList());
            } finally {
                reader.close();
            }
        }
    }

    @Test
    public void testPipelinedFlushCommands() throws Exception {
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 2, false);
            try {
                reader.sendStation("IU", "ANMO");
                reader.sendSelect("00BHZ");
                reader.flushCommands();
                reader.flushCommands(); // nothing pending
                assertEquals(V4_HELLO, reader.sendHello()[0]);
            } finally {
                reader.close();
            }
        }
    }

    @Test
    public void testPipeliningOff() throws Exception {
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null,
                cmd -> cmd.startsWith("SELECT") ? "ERROR ARGUMENTS bad selector" : null))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 2, false);
            try {
                reader.setPipelining(false);
                reader.sendStation("IU", "ANMO");
                SeedlinkException e = assertThrows(SeedlinkException.class, () -> reader.sendSelect("00BHZ"));
                assertTrue(e.getMessage().contains("SELECT 00_B_H_Z.D"), e.getMessage());
            } finally {
                reader.close();
            }
        }
    }

    @Test
    public void testPipeliningOffDrainsPending() throws Exception {
        try (FakeServer server = new FakeServer(responder(V4_HELLO, "OK", null))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 2, false);
            try {
                reader.sendStation("IU", "ANMO");
                reader.setPipelining(false);
                reader.sendSelect("00BHZ"); // reads the STATION reply first, then its own
                reader.sendData();
            } finally {
                reader.close();
            }
        }
    }

    @Test
    public void testV3NotPipelined() throws Exception {
        try (FakeServer server = new FakeServer(responder(V3_HELLO, "ERROR UNSUPPORTED", null,
                cmd -> cmd.startsWith("SELECT") ? "ERROR" : null))) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 2, false);
            try {
                assertFalse(reader.isV4());
                reader.sendStation("ANMO", "IU");
                assertThrows(SeedlinkException.class, () -> reader.sendSelect("00BHZ"));
            } finally {
                reader.close();
            }
        }
    }

    @Test
    public void testPipelinedRepliesBeforeInfo() throws Exception {
        String json = "{\"software\":\"RingServer\"}";
        byte[] info = v4Packet('J', 'I', 0, "", json.getBytes(StandardCharsets.UTF_8));
        Function<String, byte[]> deferring = deferringResponder(V4_HELLO, cmd -> "OK", null);
        try (FakeServer server = new FakeServer(cmd -> {
                if (cmd.startsWith("INFO")) {
                    // the held OKs, then the INFO packet
                    return concat(deferring.apply("END"), info);
                }
                return deferring.apply(cmd);
            })) {
            SeedlinkReader reader = new SeedlinkReader("localhost", server.port(), 2, false);
            try {
                reader.sendStation("IU", "ANMO");
                reader.sendSelect("00BHZ");
                assertEquals("RingServer", new JSONObject(reader.getInfoString("ID")).getString("software"));
            } finally {
                reader.close();
            }
        }
    }

    // ---- helpers

    static MSeed3Record referenceRecord() throws Exception {
        try (InputStream is = SeedlinkV4Test.class.getClassLoader()
                .getResourceAsStream("edu/sc/seis/seisFile/mseed3/reference-data/reference-sinusoid-FDSN-All.mseed3")) {
            return MSeed3Record.read(new DataInputStream(new ByteArrayInputStream(is.readAllBytes())));
        }
    }

    static byte[] concat(byte[]... arrays) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        for (byte[] a : arrays) {
            bos.write(a, 0, a.length);
        }
        return bos.toByteArray();
    }

    /** v4 header, 'SE', format, subformat, payload length, sequence, station id length, station id, then payload */
    static byte[] v4Packet(char format, char subformat, long seq, String stationId, byte[] payload) {
        byte[] sta = stationId.getBytes(StandardCharsets.US_ASCII);
        ByteBuffer buf = ByteBuffer.allocate(17 + sta.length + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        buf.put((byte)'S').put((byte)'E').put((byte)format).put((byte)subformat);
        buf.putInt(payload.length);
        buf.putLong(seq);
        buf.put((byte)sta.length);
        buf.put(sta);
        buf.put(payload);
        return buf.array();
    }

    static byte[] v3Packet(String seq, byte[] data) {
        return concat(("SL" + seq).getBytes(StandardCharsets.US_ASCII), data);
    }

    /**
     * Replies like a SeedLink server, the bytes to send after END are given by afterEnd.
     */
    static Function<String, byte[]> responder(String hello, String slprotoReply, byte[] afterEnd) {
        return responder(hello, slprotoReply, afterEnd, cmd -> null);
    }

    /** Like responder(), but override gives the reply line to other commands, or null for the default. */
    static Function<String, byte[]> responder(String hello, String slprotoReply, byte[] afterEnd,
                                              Function<String, String> override) {
        return cmd -> {
            String o = override.apply(cmd);
            if (o != null) {
                return (o + "\r\n").getBytes(StandardCharsets.US_ASCII);
            }
            String name = cmd.split(" ")[0];
            switch(name) {
                case "HELLO":
                    return (hello + "\r\nTest organization\r\n").getBytes(StandardCharsets.US_ASCII);
                case "SLPROTO":
                    return (slprotoReply + "\r\n").getBytes(StandardCharsets.US_ASCII);
                case "END":
                    return afterEnd;
                case "BYE":
                    return null;
                default:
                    return "OK\r\n".getBytes(StandardCharsets.US_ASCII);
            }
        };
    }

    /**
     * A v4 server that holds back replies, sending them only once the client could not be waiting for one:
     * SLPROTO and USERAGENT together when USERAGENT arrives, and all other replies when END arrives,
     * followed by afterEnd. reply gives the reply line for each command other than HELLO, END and BYE.
     */
    static Function<String, byte[]> deferringResponder(String hello, Function<String, String> reply, byte[] afterEnd) {
        ByteArrayOutputStream held = new ByteArrayOutputStream();
        return cmd -> {
            String name = cmd.split(" ")[0];
            switch(name) {
                case "HELLO":
                    return (hello + "\r\nTest organization\r\n").getBytes(StandardCharsets.US_ASCII);
                case "BYE":
                    return null;
                case "END": {
                    byte[] out = concat(held.toByteArray(), afterEnd == null ? new byte[0] : afterEnd);
                    held.reset();
                    return out;
                }
                default: {
                    byte[] line = (reply.apply(cmd) + "\r\n").getBytes(StandardCharsets.US_ASCII);
                    held.write(line, 0, line.length);
                    if (name.equals("USERAGENT")) {
                        byte[] out = held.toByteArray();
                        held.reset();
                        return out;
                    }
                    return null;
                }
            }
        };
    }

    /** Accepts one connection, records each command line (ended by CR) and writes what the responder returns. */
    static class FakeServer implements AutoCloseable {

        FakeServer(Function<String, byte[]> responder) throws IOException {
            this(responder, false);
        }

        /** If trickle, each reply is written a byte at a time, as if split over many TCP segments. */
        FakeServer(Function<String, byte[]> responder, boolean trickle) throws IOException {
            serverSocket = new ServerSocket(0);
            thread = new Thread(() -> {
                try (Socket s = serverSocket.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    StringBuilder line = new StringBuilder();
                    boolean clientGone = false;
                    int b;
                    while ((b = in.read()) != -1) {
                        if (b == '\n') {
                            continue;
                        }
                        if (b != '\r') {
                            line.append((char)b);
                            continue;
                        }
                        String cmd = line.toString();
                        line.setLength(0);
                        received.add(cmd);
                        byte[] reply = responder.apply(cmd);
                        if (reply == null || clientGone) {
                            continue;
                        }
                        try {
                            if (trickle) {
                                for (byte r : reply) {
                                    out.write(r);
                                    out.flush();
                                    Thread.sleep(1);
                                }
                            } else {
                                out.write(reply);
                                out.flush();
                            }
                        } catch(IOException e) {
                            // client closed with replies unread, keep recording the pipelined commands
                            clientGone = true;
                        }
                    }
                } catch(IOException | InterruptedException e) {
                    // closed by test
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        /** The commands received, after waiting for the client to close as pipelined commands may still be in flight. */
        List<String> commands() {
            try {
                thread.join(5000);
            } catch(InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            synchronized(received) {
                return new ArrayList<>(received);
            }
        }

        @Override
        public void close() throws IOException {
            serverSocket.close();
        }

        private final ServerSocket serverSocket;

        private final Thread thread;

        private final List<String> received = Collections.synchronizedList(new ArrayList<>());
    }
}
