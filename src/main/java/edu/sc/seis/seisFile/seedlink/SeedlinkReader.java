package edu.sc.seis.seisFile.seedlink;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.PushbackInputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONException;
import org.json.JSONObject;

import edu.sc.seis.seisFile.BuildVersion;
import edu.sc.seis.seisFile.TimeUtils;
import edu.sc.seis.seisFile.mseed.DataRecord;
import edu.sc.seis.seisFile.mseed.SeedFormatException;
import edu.sc.seis.seisFile.mseed3.MSeed3Record;


/**
 * Reader for the seedlink protocol in multistation mode. Protocol documentation can be found at
 * <a href="https://www.seiscomp.de/seiscomp3/doc/applications/seedlink.html">seedlink</a>
 * Note this implementatino assumes multistation mode. It may be possible to use this in single station mode, but
 * this has not been tested.
 * <p>
 * Connecting sends HELLO and, if the server advertises SeedLink 4 (SLPROTO:4.x), upgrades the connection to the
 * version 4 protocol with SLPROTO 4.0. Servers that only support version 3 are used as before. In version 4 the
 * STATION, SELECT, DATA and TIME helpers send the version 4 syntax, packets can carry miniSEED 3 (see
 * SeedlinkPacket.isMiniSeed3()) and INFO is returned as JSON. Code that sends its own version 3 syntax commands
 * with sendCmd() or that expects only miniSEED 2 from a server that supports version 4 should either
 * check isV4() or turn the upgrade off with the autoUpgrade constructor argument.
 * <p>
 * In version 4 commands are pipelined: STATION, SELECT and DATA are written without waiting for each reply,
 * and the replies are read at the next endHandshake(), info(), sendHello() or flushCommands(). An ERROR reply
 * is thrown from there, naming the failed command. Use setPipelining(false) to wait for each reply instead.
 * Version 3 commands always wait for each reply.
 */
public class SeedlinkReader {

    /** default of IRIS DMC */
    public SeedlinkReader() throws IOException {
        this(DEFAULT_HOST, DEFAULT_PORT);
    }

    /** default of IRIS DMC */
    public SeedlinkReader(boolean verbose) throws IOException {
        this(DEFAULT_HOST, DEFAULT_PORT, verbose);
    }

    /** uses the default port of 18000 */
    public SeedlinkReader(String host) throws IOException {
        this(host, DEFAULT_PORT);
    }

    /** uses the default port of 18000 */
    public SeedlinkReader(String host, boolean verbose) throws IOException {
        this(host, DEFAULT_PORT, verbose);
    }

    public SeedlinkReader(String host, int port) throws IOException {
        this(host, port, DEFAULT_TIMEOUT_SECOND);
    }

    public SeedlinkReader(String host, int port, boolean verbose) throws IOException {
        this(host, port, DEFAULT_TIMEOUT_SECOND, verbose);
    }

    public SeedlinkReader(String host, int port, int timeoutSeconds) throws IOException {
        this(host, port, timeoutSeconds, false);
    }

    public SeedlinkReader(String host, int port, int timeoutSeconds, boolean verbose) throws IOException {
        this(host, port, timeoutSeconds, verbose, timeoutSeconds);
    }

    public SeedlinkReader(String host, int port, int timeoutSeconds, boolean verbose, int connectTimeoutSeconds) throws IOException {
        this(host, port, timeoutSeconds, verbose, connectTimeoutSeconds, true);
    }

    /**
     * Connects to the server, upgrading to SeedLink 4 if it is supported and autoUpgrade is true.
     * @param host the server host.
     * @param port the server port.
     * @param timeoutSeconds the socket read timeout.
     * @param verbose true to print the commands sent and responses received.
     * @param connectTimeoutSeconds the socket connect timeout.
     * @param autoUpgrade true to upgrade to SeedLink 4 if the server supports it, false to stay with version 3
     *                    without sending anything extra to the server.
     * @throws IOException if an I/O Exception occurs or the protocol negotiation fails.
     */
    public SeedlinkReader(String host, int port, int timeoutSeconds, boolean verbose, int connectTimeoutSeconds, boolean autoUpgrade) throws IOException {
        setVerbose(verbose);
        this.timeoutSeconds = timeoutSeconds;
        this.connectTimeoutSeconds = connectTimeoutSeconds;
        this.autoUpgrade = autoUpgrade;
        this.seedlinkState = new SeedlinkState(host, port, sentCommands);
        try {
            initConnection();
        } catch(SeedlinkException e) {
            close();
            throw new IOException(e.getMessage(), e);
        }
    }
    public SeedlinkReader(SeedlinkState state) {
        this(state, DEFAULT_TIMEOUT_SECOND, false, DEFAULT_TIMEOUT_SECOND);
    }

    public SeedlinkReader(SeedlinkState state, int timeoutSeconds, boolean verbose, int connectTimeoutSeconds) {
        setVerbose(verbose);
        this.timeoutSeconds = timeoutSeconds;
        this.connectTimeoutSeconds = connectTimeoutSeconds;
        this.sentCommands = state.getCommandList();
        this.lastSeqNum = state.getGlobalLastSequence();
        this.seedlinkState = state;
    }

    private void initConnection() throws IOException, SeedlinkException {
        if (isVerbose()) {
            getVerboseWriter().println("Init SeedLink to "+getHost()+" "+getPort());
        }
        socket = new Socket();
        socket.connect(new InetSocketAddress(getHost(), getPort()), this.connectTimeoutSeconds*1000);
        socket.setSoTimeout(timeoutSeconds*1000);
        out = new BufferedOutputStream(socket.getOutputStream());
        in = new PushbackInputStream(new BufferedInputStream(socket.getInputStream()), 3);
        inData = new DataInputStream(in);
        helloLines = null;
        pendingReplies.clear();
        protocolVersion = 3;
        if (autoUpgrade) {
            negotiateProtocol();
        }
        alignState();
    }

    /**
     * Sends HELLO and upgrades to SeedLink 4 if the server supports it, like libslink does.
     */
    private void negotiateProtocol() throws IOException, SeedlinkException {
        String[] hello = sendHello(true);
        if (!hello[0].regionMatches(true, 0, "SeedLink", 0, "SeedLink".length())) {
            throw new SeedlinkException("Unrecognized server identification in HELLO response: '" + hello[0] + "'");
        }
        boolean serverV4 = false;
        for (String v : parseSlproto(hello[0])) {
            if (v.startsWith("4")) {
                serverV4 = true;
                if (!v.equals("4.0") && !v.equals("4") && isVerbose()) {
                    getVerboseWriter().println("Using SeedLink 4.0 instead of unsupported " + v);
                }
            }
        }
        if (!serverV4) {
            return;
        }
        // an ERROR here is fatal, there is no falling back to v3 once the server has offered v4
        String slproto = SLPROTO_COMMAND + " 4.0";
        String userAgent = USERAGENT_COMMAND + " SeisFile/" + BuildVersion.getVersion();
        // pipeline both, then read the two replies in order
        write(slproto);
        write(userAgent);
        out.flush();
        String slprotoReply = readLine();
        String userAgentReply = readLine();
        if (!slprotoReply.equals("OK")) {
            throw notOk(slproto, slprotoReply);
        }
        protocolVersion = 4;
        // USERAGENT is only for logging on the server, not worth failing
        if (!userAgentReply.equals("OK") && isVerbose()) {
            getVerboseWriter().println("USERAGENT not accepted: " + userAgentReply);
        }
    }

    private static SeedlinkException notOk(String cmd, String line) {
        return new SeedlinkException("Command " + cmd + " did not return OK" + (line.isEmpty() ? "" : ": " + line));
    }

    /**
     * True if version 4 commands are pipelined, the default.
     */
    public boolean isPipelining() {
        return pipelining;
    }

    /**
     * Turns pipelining of version 4 commands on or off. When on, STATION, SELECT and DATA replies are read at the
     * next endHandshake(), info(), sendHello() or flushCommands() and an ERROR reply is thrown from there. When off,
     * each command waits for its reply as in version 3. Has no effect on version 3 connections. SLPROTO and
     * USERAGENT are pipelined during connection regardless of this setting.
     * @param pipelining true to pipeline version 4 commands.
     */
    public void setPipelining(boolean pipelining) {
        this.pipelining = pipelining;
    }

    private boolean isPipelined() {
        return isV4() && pipelining;
    }

    /**
     * Reads the replies to any pipelined commands. If any command was not accepted, all the replies are still read
     * and an exception for the first failed command is thrown, which is also removed from the commands that are
     * replayed by reconnect and resume.
     * @throws IOException if an I/O Exception occurs.
     * @throws SeedlinkException if a pipelined command did not return OK.
     */
    public void flushCommands() throws IOException, SeedlinkException {
        if (pendingReplies.isEmpty()) {
            return;
        }
        out.flush();
        SeedlinkException first = null;
        try {
            while (!pendingReplies.isEmpty()) {
                PendingCommand pending = pendingReplies.get(0);
                String line = readLine();
                pendingReplies.remove(0);
                if (!line.equals("OK") && pending.tolerated) {
                    if (isVerbose()) {
                        getVerboseWriter().println("Command not accepted (" + pending.cmd + "), continuing via wildcard: " + line);
                    }
                } else if (!line.equals("OK")) {
                    if (pending.recorded) {
                        sentCommands.remove(sentCommands.lastIndexOf(pending.cmd));
                    }
                    if (first == null) {
                        first = notOk(pending.cmd, line);
                    }
                }
            }
        } finally {
            pendingReplies.clear();
        }
        if (first != null) {
            throw first;
        }
    }

    /** flushCommands() for methods that may only throw IOException. */
    private void flushCommandsIO() throws IOException {
        try {
            flushCommands();
        } catch(SeedlinkException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    private static class PendingCommand {
        PendingCommand(String cmd) {
            this.cmd = cmd;
        }
        final String cmd;
        /** true if added to sentCommands by sendCmd(). */
        boolean recorded = false;
        /** true if an error reply is not fatal, see sendTolerated(). */
        boolean tolerated = false;
    }

    /**
     * The state, sequence numbers and commands, may have been saved from a connection with a different
     * protocol than the one just negotiated, so convert it to match.
     */
    private void alignState() {
        if (seedlinkState.getProtocolVersion() != protocolVersion) {
            convertState(seedlinkState, protocolVersion);
            if (!lastSeqNum.isEmpty()) {
                lastSeqNum = seedlinkState.getGlobalLastSequence();
            }
        }
    }

    /**
     * Servers that support both protocols share a sequence index, so converting is just a matter
     * of hex versus decimal. The commands are changed to the syntax of the new protocol.
     */
    static void convertState(SeedlinkState state, int toProtocol) {
        int from = state.getProtocolVersion();
        state.updateGlobalSequence(convertSeq(state.getGlobalLastSequence(), from, toProtocol));
        for (Map.Entry<String, String> e : state.getMap().entrySet()) {
            e.setValue(convertSeq(e.getValue(), from, toProtocol));
        }
        List<String> converted = new ArrayList<>();
        for (String cmd : state.getCommandList()) {
            converted.add(convertCommand(cmd, from, toProtocol));
        }
        state.getCommandList().clear();
        state.getCommandList().addAll(converted);
        state.setProtocolVersion(toProtocol);
    }

    static String convertSeq(String seq, int from, int to) {
        if (from == to) {
            return seq;
        }
        return to == 4 ? seqToV4(seq) : seqToV3(seq);
    }

    /**
     * Converts a version 3 hex sequence number to the decimal of version 4.
     * @param hexSeq the version 3 sequence number.
     * @return the version 4 sequence number.
     */
    public static String seqToV4(String hexSeq) {
        return Long.toString(Long.parseLong(hexSeq.trim(), 16));
    }

    /**
     * Converts a version 4 decimal sequence number to the 24 bit, 6 digit hex of version 3.
     * @param decSeq the version 4 sequence number.
     * @return the version 3 sequence number.
     */
    public static String seqToV3(String decSeq) {
        String hex = Long.toHexString(Long.parseUnsignedLong(decSeq.trim()) & 0xFFFFFF).toUpperCase();
        while (hex.length() < 6) { hex = "0" + hex;}
        return hex;
    }

    static String convertCommand(String cmd, int from, int to) {
        if (from == to) {
            return cmd;
        }
        String[] p = cmd.trim().split(" +");
        if (to == 4) {
            if (p[0].equals("STATION") && p.length > 1) {
                // STATION sta [net]
                return "STATION " + (p.length > 2 ? p[2] : "*") + "_" + p[1];
            } else if (cmd.startsWith("SELECT ")) {
                // not split, an empty location is spaces
                return "SELECT " + toV4StreamPattern(cmd.substring("SELECT ".length()));
            } else if (p[0].equals(TIME_COMMAND)) {
                if (p.length < 2) {
                    return DATA_COMMAND;
                }
                return DATA_COMMAND + " ALL " + timeToV4(p[1]) + (p.length > 2 ? " " + timeToV4(p[2]) : "");
            } else if (p[0].equals(DATA_COMMAND) && p.length == 2) {
                return DATA_COMMAND + " " + seqToV4(p[1]);
            } else if (p[0].equals(DATA_COMMAND) && p.length > 2) {
                return DATA_COMMAND + " " + (seqToV4(p[1]).equals("0") ? "ALL" : seqToV4(p[1])) + " " + timeToV4(p[2]);
            }
        } else {
            if (p[0].equals("STATION") && p.length > 1 && p[1].indexOf('_') > 0) {
                int split = p[1].indexOf('_');
                return "STATION " + p[1].substring(split + 1) + " " + p[1].substring(0, split);
            } else if (cmd.startsWith("SELECT ")) {
                return "SELECT " + toV3Selector(cmd.substring("SELECT ".length()));
            } else if (p[0].equals(DATA_COMMAND) && p.length > 1 && p[1].equals("ALL")) {
                if (p.length == 2) {
                    return DATA_COMMAND;
                }
                return TIME_COMMAND + " " + timeToV3(p[2]) + (p.length > 3 ? " " + timeToV3(p[3]) : "");
            } else if (p[0].equals(DATA_COMMAND) && p.length == 2) {
                return DATA_COMMAND + " " + seqToV3(p[1]);
            } else if (p[0].equals(DATA_COMMAND) && p.length > 2) {
                return DATA_COMMAND + " " + seqToV3(p[1]) + " " + timeToV3(p[2]);
            }
        }
        return cmd;
    }

    static String timeToV4(String v3Time) {
        try {
            return V4_TIME_FORMAT.format(V3_TIME_FORMAT.parse(v3Time, Instant::from));
        } catch(DateTimeException e) {
            return v3Time;
        }
    }

    static String timeToV3(String v4Time) {
        try {
            return V3_TIME_FORMAT.format(Instant.parse(v4Time));
        } catch(DateTimeException e) {
            return v4Time;
        }
    }

    /**
     * Converts a version 3 selector, [LL]CCC[.T], to the version 4 stream pattern, LL_B_S_SS[.T]. Like
     * libslink, leading '-' characters or spaces mean an empty location, three character selectors match any
     * location and anything that cannot be converted, like a selector already in version 4 form, is
     * returned unchanged.
     * @param selector the version 3 selector, location and channel with an optional type.
     * @return the version 4 stream pattern.
     */
    public static String toV4StreamPattern(String selector) {
        int start = 0;
        while (start < selector.length() && (selector.charAt(start) == '-' || selector.charAt(start) == ' ')) {
            start++;
        }
        boolean emptyLocation = start > 0;
        String s = selector.substring(start);
        int dot = s.indexOf('.');
        String id = dot < 0 ? s : s.substring(0, dot);
        String type = dot < 0 ? "" : s.substring(dot);
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '?' || c == '*')) {
                return selector;
            }
        }
        switch(id.length()) {
            case 3:
                return (emptyLocation ? "" : "*") + "_" + id.charAt(0) + "_" + id.charAt(1) + "_" + id.charAt(2) + type;
            case 4:
                return id.charAt(0) + "_" + id.charAt(1) + "_" + id.charAt(2) + "_" + id.charAt(3) + type;
            case 5:
                return id.substring(0, 2) + "_" + id.charAt(2) + "_" + id.charAt(3) + "_" + id.charAt(4) + type;
            default:
                return selector;
        }
    }

    /** Reverse of toV4StreamPattern(), best effort, unchanged if not of that form. */
    static String toV3Selector(String selector) {
        Matcher m = V4_STREAM.matcher(selector);
        if (!m.matches()) {
            return selector;
        }
        String loc = m.group(1);
        if (loc.isEmpty()) {
            loc = "  ";
        } else if (loc.equals("*")) {
            loc = "";
        } else if (loc.length() != 2) {
            return selector;
        }
        return loc + m.group(2) + m.group(3) + m.group(4) + (m.group(5) == null ? "" : m.group(5));
    }

    /**
     * Pulls the SLPROTO:x.y versions, as the strings x.y, out of the first line of a HELLO response. These come after
     * the "::" that separates the capabilities from the server identification.
     * @param helloLine the first line of the HELLO response.
     * @return the versions, empty if none are advertised.
     */
    public static List<String> parseSlproto(String helloLine) {
        List<String> versions = new ArrayList<>();
        int caps = helloLine.indexOf("::");
        if (caps < 0) {
            return versions;
        }
        for (String flag : helloLine.substring(caps + 2).trim().split("\\s+")) {
            if (flag.startsWith("SLPROTO:") && flag.length() > "SLPROTO:".length()) {
                versions.add(flag.substring("SLPROTO:".length()));
            }
        }
        return versions;
    }

    /** True if the connection has been upgraded to SeedLink 4. */
    public boolean isV4() {
        return protocolVersion == 4;
    }

    /** The response to HELLO, from the upgrade negotiation or an explicit sendHello(), null if none yet. */
    public String[] getHelloLines() {
        return helloLines;
    }

    /**
     * Determine if a packet may be available.
     * This method blocks until input data is available, the end of the stream
     * is detected, or an exception is thrown.
     * @return true if a packet may be available, false if end was received.
     * @throws IOException if an I/O Exception occurs.
     * @see #readPacket()
     */
    public boolean hasNext() throws IOException {
        // check for closed connection and server sending END
        if (!isConnected()) {
            return false;
        }
        byte[] startBits = new byte[3];
        startBits[0] = (byte)in.read();
        startBits[1] = (byte)in.read();
        startBits[2] = (byte)in.read();
        String start = new String(startBits);
        if (isV4() && start.equals("ERR")) {
            // server reported an error in place of a packet, like libslink report the message
            try {
                throw new IOException("SeedLink server error: ERR" + readLine());
            } catch(SeedlinkException e) {
                throw new IOException("SeedLink server error, unable to read message", e);
            }
        }
        if (start.equals("END")) {
            if (isVerbose()) {
                getVerboseWriter().println("END received");
            }
            return false;
        } else {
            in.unread(startBits);
            return true;
        }
    }

    /** true if there is enough data in the instream to possibly read a data record.
     * This should not block, unlike hasNext() and next().
     *
     */
    public boolean available() throws IOException {
        // check for closed connection and server sending END
        if (!isConnected()) {
            return false;
        }
        return in.available() > 256;
    }

    /** Returns available() from the underlying InputStream, in bytes
     *
     */
    public int availableBytes() throws IOException {
        return in.available();
    }

	/**
	 * Get the SeedLink information string for streams.
	 *
	 * @return the SeedLink information string or null if error.
     * @throws IOException if an I/O Exception occurs.
     * @throws SeedlinkException if no packets or there is an error creating the packet.
     * @throws SeedFormatException if there is an error with the SEED format.
	 */
	public String getInfoString() throws IOException, SeedlinkException,
			SeedFormatException {
		return getInfoString(SeedlinkReader.INFO_STREAMS);
	}

	/**
	 * Get the SeedLink information string.
	 * @param infoType the information type.
	 *
	 * @return the SeedLink information string or null if error.
     * @throws IOException if an I/O Exception occurs.
     * @throws SeedlinkException if no packets or there is an error creating the packet.
     * @throws SeedFormatException if there is an error with the SEED format.
	 */
	public String getInfoString(String infoType) throws IOException, SeedlinkException,
			SeedFormatException {
		return getInfoString(infoType, true);
	}

	/**
	 * Get the SeedLink information string.
	 * @param infoType the information type.
	 * @param addNewlines true to add newlines to support XML parsing, false otherwise.
	 *
	 * @return the SeedLink information string or null if error.
     * @throws IOException if an I/O Exception occurs.
     * @throws SeedlinkException if no packets or there is an error creating the packet.
     * @throws SeedFormatException if there is an error with the SEED format.
	 */
	public String getInfoString(String infoType, boolean addNewlines) throws IOException, SeedlinkException,
			SeedFormatException {
		if (isV4()) {
			// a single JSON packet
			info(infoType);
			SeedlinkPacket jsonPacket = next();
			String json = new String(jsonPacket.getMseedBytes(), StandardCharsets.UTF_8);
			if (jsonPacket.isErrorPacket() || !jsonPacket.isInfoPacket()) {
				throw new SeedlinkException("INFO " + infoType + " did not return info: " + json);
			}
			if (addNewlines) {
				try {
					json = new JSONObject(json).toString(2);
				} catch(JSONException e) {
					// leave as is
				}
			}
			return json;
		}
		SeedlinkPacket infoPacket;
		String s;
		info(infoType);

		StringBuilder infoPacketContents = new StringBuilder();
		// ID only returns 1 packet, others might return more,
		// careful especially if data is flowing at the same time
		do {
			infoPacket = next();
			s = new String(infoPacket.getMiniSeed().getData());
			infoPacketContents.append(s);
		} while (infoPacket.isInfoContinuesPacket());
		String infoString = infoPacketContents.toString();
		if (addNewlines) {
			// add newlines to support XML parsing
			infoString = infoString.replaceAll("><", ">\n<").trim();
		}
		return infoString;
	}

    /**
     * Get the next packet.
     * This method blocks until input data is available, the end of the stream
     * is detected, or an exception is thrown.
     * @return the packet or null if none.
     * @throws IOException if an I/O Exception occurs.
     * @throws SeedlinkException if no packets or there is an error creating the packet.
     * @see #hasNext()
     * @see #readPacket()
     */
    public SeedlinkPacket next() throws IOException, SeedlinkException {
        // check for END
        if (!hasNext()) {
            throw new SeedlinkException("no more seed link packets from last command");
        }
        return readPacket();
    }

    /**
     * Read the next packet.
     * This method should be called after calling the 'hasNext' method.
     * This method blocks until input data is available, the end of the stream
     * is detected, or an exception is thrown.
     * @return the next packet.
     * @throws IOException if an I/O Exception occurs.
     * @throws SeedlinkException if there is an error creating the packet.
     * @see #hasNext()
     */
    public SeedlinkPacket readPacket() throws IOException, SeedlinkException
    {
        if (debug) {
            getVerboseWriter().println("readPacket(): blocking read for " + SeedlinkPacket.PACKET_SIZE + " bytes, available="
                    + in.available());
        }
        SeedlinkPacket slp;
        if (isV4()) {
            slp = SeedlinkPacket.readV4(inData);
            lastSeqNum = slp.getSeqNum();
            if (!slp.isInfoPacket()) {
                seedlinkState.updateGlobalSequence(lastSeqNum);
            }
        } else {
            byte[] bits = new byte[SeedlinkPacket.PACKET_SIZE];
            inData.readFully(bits);
            slp = new SeedlinkPacket(bits);
            lastSeqNum = slp.getSeqNum();
            seedlinkState.updateGlobalSequence(lastSeqNum);
        }
        if (isVerbose()) {
            String packetString = EMPTY;
            try {
                if (slp.isMiniSeed3()) {
                    MSeed3Record rec = slp.getMiniSeed3();
                    packetString = " Got a packet: " + slp.getSeqNum() + "  " + rec.getSourceIdStr() + "  "
                            + rec.getStartInstant() + " " + rec.getNumSamples();
                } else if (!slp.isMiniSeed()) {
                    packetString = " Got a packet: " + slp.getSeqNum() + "  " + slp.getFormat() + slp.getSubformat()
                            + "  " + slp.getStationId() + " " + slp.getMseedBytes().length + " bytes";
                } else {
                    DataRecord dr = slp.getMiniSeed();
                    packetString = " Got a packet: " + slp.getSeqNum() + "  " + dr.getHeader().getNetworkCode() + "  "
                            + dr.getHeader().getStationIdentifier() + "  " + dr.getHeader().getLocationIdentifier() + "  "
                            + dr.getHeader().getChannelIdentifier() + "  " + dr.getHeader().getStartTime()
                            +" "+dr.getHeader().getNumSamples();
                }
            } catch(SeedFormatException e) {
                packetString = "SeedFormatExcpetion parsing packet: " + slp.getSeqNum() + e.getMessage();
            }
            getVerboseWriter().println(packetString);
        }
        return slp;
    }

    /**
     * send an INFO command. The resulting packets can be retrieved with calls
     * to next(), checking isInfoContinuesPacket() to see if more packets will
     * be returned. INFO
     * requests should probably not be sent after the end of the handshake as
     * real data packets may arrive causing confusion. GetInfoString() is
     * preferred as it iterates over all returned packets and
     * returns the result as a single String.
     */
    public void info(String level) throws IOException {
        send("INFO " + level);
        // pipelined replies come before the INFO packets
        flushCommandsIO();
    }

    /**
     * Ends the handshaking phase and starts data flowing.
     * @throws IOException
     */
    public void endHandshake() throws IOException {
        send("END");
        // pipelined replies come before the first packet
        flushCommandsIO();
    }

    public void close() {
        if (out != null) {
            try {
                send("BYE");
            } catch (Throwable se) {
                // oh well, already closed
            }
            try {
                in.close();
                out.close();
            } catch (Throwable se) {
                // oh well, already closed
            }
        }
        try {
            socket.close();
        } catch (Throwable se) {
            // oh well, already closed
        }
        socket = null;
        in = null;
        out = null;
        pendingReplies.clear();
    }

    public boolean isConnected() {
        return socket != null && socket.isConnected();
    }

    /**
     * Does a simple reconnect, replaying the original commands and restarting data. This does
     * not resume from the last packet, so data may be lost that arrived during the outage. See
     * resume to reconnect and resume data flow from the last successful packet.
     *
     * @throws IOException
     * @throws SeedlinkException
     */
    public void reconnect() throws IOException, SeedlinkException {
        close();
        initConnection();
        for (String cmd : sentCommands) {
            internalSendCmd(cmd);
        }
        endHandshake();
    }

    /**
     * Resumes the connection at the last successful packet using the global last sequence number. Note that this assumes
     * that sequence numbers are global, not per station. Each DATA or TIME command in the original command
     * sequence is replaced with 'DATA seq' to restart with the last received sequence number.
     * If the server uses per station sequence numbering
     * then the client must keep track of sequence numbers and use resume(SeedlinkState) to supply the sequence numbers.
     *
     * @deprecated use resumeGlobalSequence
     * @throws IOException
     * @throws SeedlinkException
     */
    @Deprecated
    public void resume() throws IOException, SeedlinkException {
        close();
        initConnection();
        String nextSeq = nextSeq(seedlinkState.getGlobalLastSequence(), seedlinkState.isV4());
        for (String cmd : sentCommands) {
            if (! (cmd.startsWith(DATA_COMMAND) || cmd.startsWith(TIME_COMMAND))) {
                internalSendCmd(cmd);
            } else {
                internalSendCmd(resumeDataCommand(cmd, nextSeq, seedlinkState.isV4()));
            }
        }
        endHandshake();
    }

    public static SeedlinkReader resumeGlobalSequence(SeedlinkState seedlinkState) throws IOException, SeedlinkException {
        return resumeGlobalSequence(seedlinkState, false);
    }

    /**
     * Resumes the connection at the last successful packet using the global last sequence number. Note that this assumes
     * that sequence numbers are global, not per station. Each DATA or TIME command in the original command
     * sequence is replaced with 'DATA seq' to restart with the last received sequence number,
     * which should work with wildcards..
     * If the server uses per station sequence numbering
     * then the client must keep track of sequence numbers and use resume(SeedlinkState) to supply the sequence numbers,
     * possibly with custom commands to handle wildcards.
     *
     *
     * @throws IOException
     * @throws SeedlinkException
     */
    public static SeedlinkReader resumeGlobalSequence(SeedlinkState seedlinkState, boolean verbose) throws IOException, SeedlinkException {
        SeedlinkReader reader = new SeedlinkReader(seedlinkState);
        reader.setVerbose(verbose);
        reader.initConnection();
        String nextSeq = nextSeq(seedlinkState.getGlobalLastSequence(), seedlinkState.isV4());
        for (String cmd : seedlinkState.getCommandList()) {
            if (! (cmd.startsWith(DATA_COMMAND) || cmd.startsWith(TIME_COMMAND))) {
                reader.internalSendCmd(cmd);
            } else {
                reader.internalSendCmd(resumeDataCommand(cmd, nextSeq, seedlinkState.isV4()));
            }
        }
        return reader;
    }

    /**
     * Resumes the connection at the last successful packet using the sequence number. Note that this
     * uses a supplied per station last seq number. The map key is of the form
     * NN.SSSSS where NN is the network code and SSSSS is the station code. It is also assumed that there is
     * a DATA or TIME command in the original handshaking phase after each STATION command. Some servers allow
     * multiple STATION commands before a DATA command, but this breaks restarting each station at the
     * last sequence. The caller should call endHandshake() after creationg in order to begin data flow.
     * <p>
     * STATION commands with wildcards are handled like libslink does. Each station in the state that matches
     * a wildcarded STATION, and has no STATION of its own, is resumed from its own sequence number with the
     * SELECT commands of the matching wildcarded STATION commands. These are sent after the STATION commands
     * without wildcards and before the wildcarded STATION commands, which then request the next available data
     * so that stations not seen before the interruption are still received. An error for one of these
     * tracked stations, for example a station no longer on the server, is not fatal as the wildcard
     * still covers it. The commands for tracked stations are not added to the command list of the state.
     * Per station sequence numbers are only kept if the client calls SeedlinkState.update(SeedlinkPacket)
     * for each packet.
     *
     * @throws IOException
     * @throws SeedlinkException
     */
    public static SeedlinkReader resume(SeedlinkState seedlinkState, boolean verbose) throws IOException, SeedlinkException {
        SeedlinkReader reader = new SeedlinkReader(seedlinkState);
        reader.setVerbose(verbose);
        reader.initConnection();
        if (reader.isVerbose()) {
            for (String k : seedlinkState.keySet()) {
                reader.getVerboseWriter().println("Resume: '" + k + "' after " + seedlinkState.getMap().get(k));
            }
        }
        // the commands were converted to the negotiated protocol by initConnection()
        boolean v4 = seedlinkState.isV4();
        List<StationGroup> wildcards = new ArrayList<>();
        Set<String> explicit = new HashSet<>();
        // STATION commands without wildcards first, in their original order
        for (StationGroup g : groupCommands(seedlinkState.getCommandList(), v4)) {
            if (g.isWildcard()) {
                wildcards.add(g);
                continue;
            }
            if (g.stationCmd != null) {
                explicit.add(g.pattern);
            }
            for (String cmd : g.commands()) {
                reader.internalSendCmd(cmd);
            }
            if (g.dataCmd != null) {
                if (g.stationCmd != null && seedlinkState.contains(g.net, g.sta)) {
                    String staSeq = seedlinkState.getForStation(g.net, g.sta);
                    reader.internalSendCmd(resumeDataCommand(g.dataCmd, nextSeq(staSeq, v4), v4));
                } else {
                    System.out.println("Last for station not found: " + g.sta);
                    reader.internalSendCmd(DATA_COMMAND);
                }
            }
        }
        if (wildcards.isEmpty()) {
            return reader;
        }
        // then the stations received via wildcards, each from its own sequence number
        List<String> keys = new ArrayList<>(seedlinkState.keySet());
        Collections.sort(keys);
        for (String key : keys) {
            int dot = key.indexOf('.');
            if (dot < 0) {
                continue;
            }
            String net = key.substring(0, dot);
            String sta = key.substring(dot + 1);
            String id = net + "_" + sta;
            if (explicit.contains(id)) {
                continue;
            }
            List<StationGroup> matched = new ArrayList<>();
            for (StationGroup g : wildcards) {
                if (globMatch(id, g.pattern)) {
                    matched.add(g);
                }
            }
            if (matched.isEmpty()) {
                continue;
            }
            if (!TRACKABLE_STATION_ID.matcher(id).matches()) {
                if (reader.isVerbose()) {
                    reader.getVerboseWriter().println("Not tracking station ID with unsupported characters: '" + id + "'");
                }
                continue;
            }
            List<String> selects = wildcardSelects(matched);
            if (selects == null) {
                if (reader.isVerbose()) {
                    reader.getVerboseWriter().println("Not tracking " + id + ", negated selectors of multiple wildcard entries");
                }
                continue;
            }
            String dataCmd = DATA_COMMAND;
            for (StationGroup g : matched) {
                if (g.dataCmd != null) {
                    dataCmd = g.dataCmd;
                    break;
                }
            }
            String stationCmd = v4 ? "STATION " + id : "STATION " + sta + " " + net;
            if (!reader.sendTolerated(stationCmd)) {
                // like libslink, skip to the next station
                continue;
            }
            for (String select : selects) {
                reader.sendTolerated(select);
            }
            String staSeq = seedlinkState.getMap().get(key);
            reader.sendTolerated(resumeDataCommand(dataCmd, nextSeq(staSeq, v4), v4));
        }
        // last the wildcards, for the next available data as each station seen resumes on its own
        for (StationGroup g : wildcards) {
            for (String cmd : g.commands()) {
                reader.internalSendCmd(cmd);
            }
            if (g.dataCmd != null) {
                reader.internalSendCmd(DATA_COMMAND);
            }
        }
        return reader;
    }

    /**
     * Combines the SELECT commands of the wildcarded STATION groups matching a station, removing duplicates,
     * like libslink.
     * @return the SELECT commands, empty if any group selects all streams, or null if the selectors of
     * multiple groups cannot be combined because some are negated.
     */
    static List<String> wildcardSelects(List<StationGroup> matched) {
        Set<String> selects = new LinkedHashSet<>();
        boolean allSelected = false;
        boolean negated = false;
        for (StationGroup g : matched) {
            List<String> groupSelects = g.selects();
            if (groupSelects.isEmpty()) {
                allSelected = true;
            }
            for (String s : groupSelects) {
                if (s.substring("SELECT".length()).trim().startsWith("!")) {
                    negated = true;
                }
                selects.add(s);
            }
        }
        if (allSelected) {
            return new ArrayList<>();
        }
        if (matched.size() > 1 && negated) {
            return null;
        }
        return new ArrayList<>(selects);
    }

    /**
     * Splits the commands into groups, each a STATION command and the commands up to its DATA or TIME command.
     * Commands before the first STATION are in a group without a STATION. A STATION without a DATA or TIME
     * before the next STATION gets a DATA.
     */
    static List<StationGroup> groupCommands(List<String> commands, boolean v4) {
        List<StationGroup> groups = new ArrayList<>();
        StationGroup current = null;
        for (String cmd : commands) {
            if (cmd.startsWith("STATION")) {
                if (current != null && current.stationCmd != null && current.dataCmd == null) {
                    // repeated STATION without a DATA or TIME, send DATA anyway
                    current.dataCmd = DATA_COMMAND;
                }
                current = new StationGroup(cmd, v4);
                groups.add(current);
            } else {
                if (current == null || current.dataCmd != null) {
                    current = new StationGroup(null, v4);
                    groups.add(current);
                }
                if (cmd.startsWith(DATA_COMMAND) || cmd.startsWith(TIME_COMMAND)) {
                    current.dataCmd = cmd;
                } else {
                    current.body.add(cmd);
                }
            }
        }
        return groups;
    }

    /** A STATION command with the SELECT and other commands after it and its DATA or TIME command. */
    static class StationGroup {

        StationGroup(String stationCmd, boolean v4) {
            this.stationCmd = stationCmd;
            if (stationCmd == null) {
                return;
            }
            String[] p = stationCmd.trim().split(" +");
            if (v4) {
                // STATION NET_STA
                String arg = p.length > 1 ? p[1] : "*";
                int split = arg.indexOf('_');
                net = split < 0 ? "*" : arg.substring(0, split);
                sta = split < 0 ? arg : arg.substring(split + 1);
            } else {
                // STATION sta [net]
                sta = p.length > 1 ? p[1] : "*";
                net = p.length > 2 ? p[2] : "*";
            }
            pattern = net + "_" + sta;
        }

        /** null for commands before the first STATION. */
        final String stationCmd;
        String net;
        String sta;
        /** NET_STA, possibly with wildcards. */
        String pattern;
        final List<String> body = new ArrayList<>();
        String dataCmd;

        boolean isWildcard() {
            return stationCmd != null && containsWildcard(pattern);
        }

        /** The STATION and the commands after it, without the DATA or TIME. */
        List<String> commands() {
            List<String> out = new ArrayList<>();
            if (stationCmd != null) {
                out.add(stationCmd);
            }
            out.addAll(body);
            return out;
        }

        List<String> selects() {
            List<String> out = new ArrayList<>();
            for (String cmd : body) {
                if (cmd.startsWith("SELECT")) {
                    out.add(cmd);
                }
            }
            return out;
        }
    }

    /**
     * Matches text against a pattern where '*' matches any characters and '?' matches one character.
     */
    static boolean globMatch(String text, String pattern) {
        StringBuilder regex = new StringBuilder();
        StringBuilder literal = new StringBuilder();
        for (char c : pattern.toCharArray()) {
            if (c == '*' || c == '?') {
                if (literal.length() > 0) {
                    regex.append(Pattern.quote(literal.toString()));
                    literal.setLength(0);
                }
                regex.append(c == '*' ? ".*" : ".");
            } else {
                literal.append(c);
            }
        }
        if (literal.length() > 0) {
            regex.append(Pattern.quote(literal.toString()));
        }
        return text.matches(regex.toString());
    }

    public static String createResumeDataCommand(String lastNet, String lastStation, SeedlinkState state) {
        if (state.contains(lastNet, lastStation)) {
            String staSeq = state.getForStation(lastNet, lastStation);
            return DATA_COMMAND + " " + nextSeq(staSeq, state.isV4());
        } else {
            System.out.println("Last for station not found: "+lastStation);
            return DATA_COMMAND;
        }
    }
    /**
     * Creates the DATA command to resume after a DATA or TIME command. In version 4 the DATA command
     * keeps the time window, DATA seq [start [end]], so like libslink the window is kept when resuming.
     * @param cmd the original DATA or TIME command.
     * @param nextSeq the sequence number to resume from.
     * @param v4 true if the commands are version 4.
     * @return the DATA command.
     */
    static String resumeDataCommand(String cmd, String nextSeq, boolean v4) {
        String[] p = cmd.trim().split(" +");
        if (v4 && p[0].equals(DATA_COMMAND) && p.length > 2) {
            return DATA_COMMAND + " " + nextSeq + " " + String.join(" ", Arrays.copyOfRange(p, 2, p.length));
        }
        return DATA_COMMAND + " " + nextSeq;
    }

    public static String nextSeq(String seq) {
        // version 3 sequence numbers are 24 bit and wrap at FFFFFF
        String next = Integer.toHexString((Integer.parseInt(seq, 16) +1) & 0xFFFFFF).toUpperCase();
        while (next.length()<6) { next = "0"+next;}
        return next;
    }

    /**
     * Gets the next sequence number.
     * @param seq the last sequence number.
     * @param v4 true for the decimal of version 4, false for the hex of version 3.
     * @return the sequence number after seq.
     */
    public static String nextSeq(String seq, boolean v4) {
        return v4 ? nextSeqV4(seq) : nextSeq(seq);
    }

    /** Gets the next decimal, version 4, sequence number. */
    public static String nextSeqV4(String seq) {
        return Long.toUnsignedString(Long.parseUnsignedLong(seq.trim()) + 1);
    }

    public static boolean containsWildcard(String cmd) {
        return cmd.contains("*") || cmd.contains("?");
    }

    public String[] sendHello() throws IOException, SeedlinkException {
        return sendHello(false);
    }

    /**
     * Sends HELLO and returns the two line response, the server identification and the organization.
     *
     * @param useCached if true and HELLO has already been sent on this connection, such as when
     *                  upgrading to SeedLink 4, return that response instead of sending HELLO again.
     * @return the server identification and the organization.
     * @throws IOException if an I/O Exception occurs.
     * @throws SeedlinkException if a SeedLink error occurs.
     */
    public String[] sendHello(boolean useCached) throws IOException, SeedlinkException {
        if (useCached && helloLines != null) {
            return helloLines;
        }
        flushCommands();
        send("HELLO");
        String[] lines = new String[2];
        lines[0] = readLine();
        lines[1] = readLine();
        helloLines = lines;
        return lines;
    }

    protected String readLine() throws IOException, SeedlinkException {
        StringBuffer buf = new StringBuffer();
        int next = in.read();
        // read the whole line even if it arrives in pieces, like libslink
        while (next != '\r' && next != '\n') {
            if (next == -1) {
                // oops, no more bytes in stream
                throw new SeedlinkException("read returned -1, socket closed??? buf="+buf);
            }
            buf.append((char) next);
            next = in.read();
        }
        if (isVerbose()) {
            getVerboseWriter().println("recv '"+buf+"'");
        }

        // next should now be a \n, so just eat it
        // next == -1 means stream closed, so skip unread
        next = in.read();
        if (next != '\n' && next != '\r' && next != -1 ) {
            in.unread(next);
        }
        return buf.toString();
    }

    /**
     * Sends a SeedLink modifier command, generally should be limited to
     * STATION, SELECT, FETCH, DATA and TIME.
     *
     * @param cmd the command.
     * @throws SeedlinkException if a SeedLink error occurs.
     * @throws IOException if an I/O Exception occurs.
     */
    public void sendCmd(String cmd) throws IOException, SeedlinkException {
        internalSendCmd(cmd);
        sentCommands.add(cmd);
        if (isPipelined()) {
            pendingReplies.get(pendingReplies.size() - 1).recorded = true;
        }
    }

    /**
     * Select the stream. This sends a STATION followed by a SELECT command.
     * @deprecated use selectData() or selectTime() instead
     * @param network the network.
     * @param station the station.
     * @param location the location or empty if none.
     * @param channel the channel.
     * @throws SeedlinkException if a SeedLink error occurs.
     * @throws IOException if an I/O Exception occurs.
     */
    @Deprecated
    public void select(String network, String station, String location, String channel) throws SeedlinkException, IOException {
    	select(network, station, location, channel, DATA_TYPE);
    }

    public void selectData(String network, String station, List<String> locchan) throws SeedlinkException, IOException {
        selectDataOfType(network, station, locchan, DATA_TYPE);
    }


    /**
     * Utility function to select the stream. This sends a STATION followed by a SELECT command.
     *
     * @deprecated use selectData() or selectTime() instead
     * @param network the network.
     * @param station the station.
     * @param locchan list of location channel.
     * @param type the data type.
     * @throws SeedlinkException
     * @throws IOException
     */
    @Deprecated
    public void selectOfType(String network, String station, List<String> locchan, String type) throws SeedlinkException, IOException {
        sendStation(network, station);
        if (locchan.isEmpty()) {
            sendSelect("???");
            sendSelect("?????");
        }
        for (String lc : locchan) {
            sendSelect(lc, type);
        }
    }

    public void selectDataOfType(String network, String station, List<String> locchan, String type) throws SeedlinkException, IOException {
        selectOfType(network, station, locchan, type);
        sendData();
    }

    public void selectData(String network, String station, List<String> locchan, String seqNum) throws SeedlinkException, IOException {
        selectDataOfType(network, station, locchan, seqNum, DATA_TYPE);
    }

    public void selectDataOfType(String network, String station, List<String> locchan, String seqNum, String type) throws SeedlinkException, IOException {
        selectOfType(network, station, locchan, type);
        sendData(seqNum);
        if ( ! (containsWildcard(network) || containsWildcard(station))) {
            seedlinkState.put(network, station, seqNum);
        }
    }

    public void selectData(String network, String station, List<String> locchan, Instant start) throws SeedlinkException, IOException {
        selectDataOfType(network, station, locchan, start, DATA_TYPE);
    }

    public void selectDataOfType(String network, String station, List<String> locchan, Instant start, String type) throws SeedlinkException, IOException {
        selectOfType(network, station, locchan, type);
        sendData(start);
    }

    public void selectTime(String network, String station, List<String> locchan, Instant start) throws SeedlinkException, IOException {
        selectTimeOfType(network, station, locchan, start, null, DATA_TYPE);
    }

    public void selectTime(String network, String station, List<String> locchan, Instant start, Instant end) throws SeedlinkException, IOException {
        selectTimeOfType(network, station, locchan, start, end, DATA_TYPE);
    }

    public void selectTimeOfType(String network, String station, List<String> locchan, Instant start, Instant end, String type) throws SeedlinkException, IOException {
        selectOfType(network, station, locchan, type);
        sendTime(start, end);
    }

    /**
     * Utility function to select the stream. This sends a STATION followed by a SELECT command.
     *
     * @deprecated use selectData() or selectTime() instead
     * @param network the network.
     * @param station the station.
     * @param location the location or empty if none.
     * @param channel the channel.
     * @param type the data type.
     * @throws SeedlinkException
     * @throws IOException
     */
    @Deprecated
    public void select(String network, String station, String location, String channel, String type) throws SeedlinkException, IOException {
        if (channel.isEmpty()) {channel = "???";}
        sendStation(network, station);
        sendSelect(location + channel, type);
    }

    /**
     * Send a STATION command for the given network and station. If either is length zero, a wildcard of "*"
     * is inserted in its place.
     * In the Seedlink protocol, a STATION command should be followed by one or more
     * SELECT commands. See sendSelect().
     *
     * @param network the network.
     * @param station the station.
     * @throws SeedlinkException
     * @throws IOException
     */
    public void sendStation(String network, String station) throws SeedlinkException, IOException {
        if (network.isEmpty()) {network = "*";}
        if (station.isEmpty()) {station = "*";}
        if (isV4()) {
            sendCmd("STATION " + network + "_" + station);
        } else {
            sendCmd("STATION " + station + " " + network);
        }
    }

    /**
     * Send a SELECT command for the given location-channel and with type of 'D'.
     * In the Seedlink protocol, a STATION command should be followed by one or more
     * SELECT commands. See sendStation().
     * @param locationChannel the combined location and channel, eg 00HHZ.
     * @throws SeedlinkException
     * @throws IOException
     */
    public void sendSelect(String locationChannel) throws SeedlinkException, IOException {
        sendSelect( locationChannel, DATA_TYPE);
    }

    /**
     * Send a SELECT command for the given location-channel and type.
     * In the Seedlink protocol, one or more SELECT commands should follow a STATION command. See
     * sendStation().
     * @param locationChannel the combined location and channel, eg 00HHZ.
     * @param type the data type.
     * @throws SeedlinkException
     * @throws IOException
     */
    public void sendSelect(String locationChannel, String type) throws SeedlinkException, IOException {
        if (locationChannel.isEmpty()) {locationChannel = "*";}
        String selector = locationChannel + "." + type;
        sendCmd("SELECT " + (isV4() ? toV4StreamPattern(selector) : selector));
    }

    /**
     * Start the data transfer.
     * @deprecated use repeated selectData() or selectTime() followed by endHandshake()
     * @throws SeedlinkException if a SeedLink error occurs.
     * @throws IOException if an I/O Exception occurs.
     */
    @Deprecated
    public void startData() throws SeedlinkException, IOException {
		startData(EMPTY, EMPTY);
    }


    /**
     * Start the data transfer. Note the DMC only goes back 48 hours.
     * The start and end time format is year,month,day,hour,minute,second,
     * e.g. '2002,08,05,14,00'.
     * @deprecated use repeated selectTime() followed by endHandshake()
     * @param start the start time or null if none.
     * @param end the end time or null if none (ignored if no start time.)
     * @throws SeedlinkException if a SeedLink error occurs.
     * @throws IOException if an I/O Exception occurs.
     */
    @Deprecated
    public void startData(Instant start, Instant end) throws SeedlinkException, IOException {
        DateTimeFormatter seedlinkFormat = TimeUtils.createFormatter("yyyy,MM,dd,HH,mm,ss");
        String startStr = start == null ? "" : seedlinkFormat.format(start);
        String endStr = end == null ? "" : seedlinkFormat.format(end);
        startData(startStr, endStr);
    }

    /**
     * Start the data transfer. Note the DMC only goes back 48 hours.
     * The start and end time format is year,month,day,hour,minute,second,
     * e.g. '2002,08,05,14,00'.
     * @deprecated use repeated selectData() followed by endHandshake()
     * @param start the start time or empty string if none.
     * @param end the end time or empty string if none (ignored if no start time.)
     * @throws SeedlinkException if a SeedLink error occurs.
     * @throws IOException if an I/O Exception occurs.
     */
    @Deprecated
    public void startData(String start, String end) throws SeedlinkException, IOException {
    	if (start == null || start.isEmpty()) {
    		sendCmd(DATA_COMMAND);
    	} else if (end == null || end.isEmpty()) {
    		sendCmd(TIME_COMMAND + " " + start);
    	} else {
    		sendCmd(TIME_COMMAND + " " + start + " " + end);
    	}
        endHandshake(); // let 'er rip
    }

    public void sendData() throws SeedlinkException, IOException {
        sendCmd(DATA_COMMAND);
    }

    public void sendData(String seqNum) throws SeedlinkException, IOException {
        sendCmd(DATA_COMMAND+" "+seqNum);
    }

    public void sendData(Instant start) throws SeedlinkException, IOException {
        sendData(isV4() ? "ALL" : "000000", start);
    }

    public void sendData(String seqNum, Instant start) throws SeedlinkException, IOException {
        if (isV4()) {
            sendCmd(DATA_COMMAND + " " + seqNum + (start == null ? "" : " " + V4_TIME_FORMAT.format(start)));
            return;
        }
        DateTimeFormatter seedlinkFormat = TimeUtils.createFormatter("yyyy,MM,dd,HH,mm,ss");
        String startStr = start == null ? "" : seedlinkFormat.format(start);
        sendCmd(DATA_COMMAND+" "+seqNum+" "+startStr);
    }

    public void sendTime(Instant start) throws SeedlinkException, IOException {
        sendTime(start, null);
    }

    public void sendTime(Instant start, Instant end) throws SeedlinkException, IOException {
        if (isV4()) {
            // TIME is gone in v4, DATA takes the time window
            if (start == null) {
                if (end != null && isVerbose()) {
                    getVerboseWriter().println("End time without a start time is not supported, ignoring");
                }
                sendCmd(DATA_COMMAND);
            } else {
                sendCmd(DATA_COMMAND + " ALL " + V4_TIME_FORMAT.format(start)
                        + (end == null ? "" : " " + V4_TIME_FORMAT.format(end)));
            }
            return;
        }
        DateTimeFormatter seedlinkFormat = TimeUtils.createFormatter("yyyy,MM,dd,HH,mm,ss");
        String startStr = start == null ? "" : seedlinkFormat.format(start);
        String endStr = end == null ? "" : seedlinkFormat.format(end);
        sendCmd(TIME_COMMAND+" "+startStr+" "+endStr);
    }

    /**
     *
     * @deprecated use repeated selectData(String network, String station, List&lt;String&gt; locchan, int seqNum) followed by endHandshake()
     * @param seqNum
     * @throws SeedlinkException
     * @throws IOException
     */
    @Deprecated
    public void restartData(String seqNum) throws SeedlinkException, IOException {
        lastSeqNum = seqNum;
        seedlinkState.updateGlobalSequence(seqNum);
        sendCmd(DATA_COMMAND+" "+lastSeqNum);
        endHandshake();
    }

    protected void internalSendCmd(String cmd) throws IOException, SeedlinkException {
        if (isPipelined()) {
            // the reply is read later by flushCommands()
            write(cmd);
            pendingReplies.add(new PendingCommand(cmd));
            return;
        }
        // replies still pending from before pipelining was turned off come first
        flushCommands();
        send(cmd);
        String line = readLine();
        if (!line.equals("OK")) {
            throw notOk(cmd, line);
        }
    }

    /**
     * Sends a command whose error reply is not fatal, like libslink does for a station that a wildcard also
     * covers. Not added to the commands replayed by reconnect and resume.
     * @return false if not accepted, always true when pipelined as the reply is read later.
     */
    private boolean sendTolerated(String cmd) throws IOException, SeedlinkException {
        if (isPipelined()) {
            write(cmd);
            PendingCommand pending = new PendingCommand(cmd);
            pending.tolerated = true;
            pendingReplies.add(pending);
            return true;
        }
        flushCommands();
        send(cmd);
        String line = readLine();
        if (!line.equals("OK")) {
            if (isVerbose()) {
                getVerboseWriter().println("Command not accepted (" + cmd + "), continuing via wildcard: " + line);
            }
            return false;
        }
        return true;
    }

    void send(String cmd) throws IOException {
        write(cmd);
        out.flush();
    }

    /** Writes the command without flushing. */
    private void write(String cmd) throws IOException {
        if (isVerbose()) {
            getVerboseWriter().println("send '" + cmd + "'");
        }
        out.write((cmd + "\r").getBytes());
    }

    PushbackInputStream in;

    DataInputStream inData;

    BufferedOutputStream out;

    private Socket socket;

    boolean verbose = false;

    boolean debug = false;

    int timeoutSeconds;

    int connectTimeoutSeconds;

    List<String> sentCommands = new ArrayList<>();

    private int protocolVersion = 3;

    private boolean autoUpgrade = true;

    private boolean pipelining = true;

    /** Pipelined commands whose replies have not been read yet, in the order sent. */
    private final List<PendingCommand> pendingReplies = new ArrayList<>();

    private String[] helloLines;

    SeedlinkState seedlinkState;

    private PrintWriter verboseWriter;

    public boolean isVerbose() {
        return verbose;
    }

    public void setVerbose(boolean verbose) {
        this.verbose = verbose;
        if (verboseWriter == null) {
            verboseWriter = new PrintWriter(System.out, true);
        }
    }

    public PrintWriter getVerboseWriter() {
        if (this.verbose && verboseWriter == null) {
            verboseWriter = new PrintWriter(System.out, true);
        }
        return verboseWriter;
    }

    public void setVerboseWriter(PrintWriter verboseWriter) {
        this.verboseWriter = verboseWriter;
    }

    public String getHost() {
        return seedlinkState.getHost();
    }

    public int getPort() {
        return seedlinkState.getPort();
    }

    /**
     * SeedlinkState is a utility
     * object to allow the client to keep track of the last sequence number for each station and the sequence
     * of commands that affect data that were sent to the server. SeedlinkReader does not automatically
     * keep track of these per station sequence numbers as it requires parsing the miniseed records. Clients that
     * desire this should call SeedlinkState.update(SeedlinkPacket) to update the per station sequence number.
     * This includes stations received via STATION wildcards, which resume(SeedlinkState, boolean) then resumes
     * individually.
     */
    public SeedlinkState getState() {
        return seedlinkState;
    }

    public String lastSeqNum = "";

	public static final String EMPTY = "";

    public static final String DATA_TYPE = "D";

    public static final String DATA_COMMAND = "DATA";

    public static final String TIME_COMMAND = "TIME";

    public static final String SLPROTO_COMMAND = "SLPROTO";

    public static final String USERAGENT_COMMAND = "USERAGENT";

    private static final DateTimeFormatter V3_TIME_FORMAT = TimeUtils.createFormatter("yyyy,MM,dd,HH,mm,ss");

    private static final DateTimeFormatter V4_TIME_FORMAT = TimeUtils.createFormatter("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'");

    /** The version 4 stream id, LL_B_S_SS[.T], location then band, source and subsource. */
    private static final Pattern V4_STREAM = Pattern.compile("^([^_.]{0,2})_(.)_(.)_(.)(\\..*)?$");

    /** Station IDs that can be tracked from wildcards, as libslink allows. */
    private static final Pattern TRACKABLE_STATION_ID = Pattern.compile("^[A-Za-z0-9_-]+$");

    public static final String EARTHSCOPE_HOST = "rtserve.earthscope.org";
    public static final int EARTHSCOPE_PORT = 18000;

    public static final String DEFAULT_HOST = EARTHSCOPE_HOST;

    public static final int DEFAULT_PORT = EARTHSCOPE_PORT;

    public static final int DEFAULT_TIMEOUT_SECOND = 120;

    public static final String INFO_ID = "ID";

    public static final String INFO_CAPABILITIES = "CAPABILITIES";

    public static final String INFO_STATIONS = "STATIONS";

    public static final String INFO_STREAMS = "STREAMS";

    public static final String INFO_GAPS = "GAPS";

    public static final String INFO_CONNECTIONS = "CONNECTIONS";

    public static final String INFO_ALL = "ALL";

    public static final String INFO_FORMATS = "FORMATS";
}
