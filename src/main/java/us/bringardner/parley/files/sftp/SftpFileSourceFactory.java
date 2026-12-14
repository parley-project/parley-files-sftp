/**
 * <PRE>
 * 
 * Copyright Tony Bringarder 1998, 2025 <A href="http://bringardner.com/tony">Tony Bringardner</A>
 * 
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       <A href="http://www.apache.org/licenses/LICENSE-2.0">http://www.apache.org/licenses/LICENSE-2.0</A>
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 *  </PRE>
 *   
 *   
 *	@author Tony Bringardner   
 *
 *
 * ~version~V000.01.06-V000.01.05-V000.01.04-V000.01.03-V000.01.02-V000.01.01-V000.01.00-V000.00.01-V000.00.00-
 */
package us.bringardner.parley.files.sftp;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.lang.ref.Cleaner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;

import us.bringardner.parley.files.ConnectionSetting;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.FileSourceUser;
import us.bringardner.parley.files.sftp.spi.SftpAttributes;
import us.bringardner.parley.files.sftp.spi.SftpChannel;
import us.bringardner.parley.files.sftp.spi.SftpEntry;
import us.bringardner.parley.files.sftp.spi.SshConnection;
import us.bringardner.parley.files.credentials.CredentialRef;
import us.bringardner.parley.files.sftp.spi.SshProvider;
import us.bringardner.parley.files.sftp.spi.SshProviders;
import us.bringardner.parley.files.sftp.spi.SshSettings;
import us.bringardner.parley.core.util.Hex;

/**
 * FileSource factory for SFTP. The SSH library is a provider found at run time
 * (see {@link SshProviders}): parley-files-sftp-parley-ssh, -jsch, -mina or any other
 * on the class path. The "implementation" connection property (or the system
 * property parley.files.sftp.implementation) chooses one; without it, parley's is used
 * if it is there, else the only one there.
 * <p>
 * <h2>Locks, atomic create and FileChannel</h2>
 * <ul>
 * <li><b>Locks:</b> {@code PROCESS} scope: this JVM only. SFTP (version 3, what servers offer) has no file locks, so other clients of the server aren't kept out. Range locks work within the JVM.</li>
 * <li><b>Atomic create:</b> {@code createNewFile()} is atomic: an exclusive open ({@code SSH_FXF_EXCL}) with the parley-ssh and MINA providers; JSch can't send that flag, so it writes an empty file under its own name and moves it to the path with a hard link ({@code hardlink@openssh.com}) or a plain rename, which the server refuses if the path is taken (only a server with OpenSSH's replacing rename but no hard links gets a check-then-create). {@code mkdir()} is atomic.</li>
 * <li><b>FileChannel:</b> reads and writes through the file's streams and random access (JSch can't write at a position).</li>
 * <li><b>map():</b> {@code READ_ONLY} and {@code PRIVATE} map a local copy of the region, read when it is mapped; {@code READ_WRITE} throws {@code UnsupportedOperationException} (a copy can't write back).</li>
 * <li><b>force():</b> sends what is held, then asks the server to sync the file ({@code fsync@openssh.com}) where the provider and the server can: parley-ssh and MINA send it when the server offers it; JSch can't, so it only sends the data.</li>
 * </ul>
 * See parley-files' README ("Locking") for the rules every file system keeps.
 */
public class SftpFileSourceFactory extends FileSourceFactory implements ElevatableFileSourceFactory {


	/**
	 *
	 */
	private static final long serialVersionUID = 1L;

	public static final String FACTORY_ID = "sftp";

	public static final String PROP_SESSION_KEY = "sessionKey";
	public static final String PROP_HOST = "host";
	public static final String PROP_PORT = "port";
	public static final String PROP_USER = "user";
	public static final String PROP_PRIVATE_KEY_FILE_NAME = "identityFile";
	public static final String PROP_PRIVATE_KEY = "privateKey";
	public static final String PROP_PASSWORD = "password";
	/**
	 * How to log in: {@link #AUTH_PASSWORD}, {@link #AUTH_KEY_FILE}, {@link #AUTH_KEY} or
	 * {@link #AUTH_AGENT}. It decides which of password, identityFile and privateKey a form
	 * asks for. Reading it is optional: when it's missing it's worked out from which of those
	 * are set (ssh-agent is used only when it says so).
	 */
	public static final String PROP_AUTH = "auth";
	public static final String AUTH_PASSWORD = "Password";
	public static final String AUTH_KEY_FILE = "Private Key File";
	public static final String AUTH_KEY = "Private Key";
	/**
	 * Log in with the keys an ssh-agent holds (SSH_AUTH_SOCK, or the Windows OpenSSH agent):
	 * the agent signs, so the private key never reaches this program. Supported by the jsch
	 * SSH library.
	 */
	public static final String AUTH_AGENT = "Agent";
	/** Path of a known_hosts file used to check the server's host key. */
	public static final String PROP_KNOWN_HOSTS = "knownHosts";
	/**
	 * "yes" (the default since batch 22) connects only to servers whose host
	 * key is in the known_hosts file (PROP_KNOWN_HOSTS, else
	 * ~/.ssh/known_hosts); "no" accepts any server, which lets one be
	 * impersonated.
	 */
	public static final String PROP_STRICT_HOST_KEY_CHECKING = "strictHostKeyChecking";
	public static final String DEFAULT_STRICT_HOST_KEY_CHECKING = "yes";
	public static final String PROP_CONNECT_TIMEOUT = "connectTimeout";
	public static final String PROP_SERVER_ALIVE_INTERVAL = "serverAliveInterval";
	/** The SSH provider to use by name ("parley", "jsch", "mina", ...); empty: see SshProviders. */
	public static final String PROP_IMPLEMENTATION = "implementation";
	/**
	 * How long a file's attributes (exists, size, times, type, owner) are
	 * trusted before the server is asked again, a duration (2s): 0 = always ask,
	 * -1 = until refresh(). Directory listings are never cached.
	 */
	public static final String PROP_ATTRIBUTE_CACHE_TTL = "attributeCacheTtl";
	/** System property with the JVM-wide default for PROP_ATTRIBUTE_CACHE_TTL. */
	public static final String SYSTEM_PROPERTY_ATTRIBUTE_CACHE_TTL = "parley.files.sftp.attributeCacheTtl";
	public static final long DEFAULT_ATTRIBUTE_CACHE_TTL = 2000;
	public static final int DEFAULT_PORT = 22;
	public static final int DEFAULT_CONNECT_TIMEOUT = 30_000;
	public static final int DEFAULT_SERVER_ALIVE_INTERVAL = 30_000;
	/**
	 * Most SFTP channels (plus command channels) open at once on a shared
	 * connection; see SftpChannelPool. Servers limit them: OpenSSH allows 10
	 * per connection (MaxSessions). Not part of the session key: the first
	 * factory to connect sets it for everyone sharing the connection.
	 * At least 2 keeps a channel for calls (stat, list...) while streams are
	 * open; with 1, a call waits until no stream is open.
	 */
	public static final String PROP_MAX_CHANNELS = "maxChannels";
	public static final int DEFAULT_MAX_CHANNELS = 8;
	/**
	 * How long to wait for a channel when all maxChannels are in use, a duration,
	 * before failing (0 = fail at once). Set like PROP_MAX_CHANNELS.
	 */
	public static final String PROP_CHANNEL_WAIT_TIMEOUT = "channelWaitTimeout";
	public static final long DEFAULT_CHANNEL_WAIT_TIMEOUT = 30_000;
	/**
	 * "true": getOutputStream() without append writes to a temporary file
	 * beside the target and puts it in place when the stream is closed, so a
	 * failed or interrupted write leaves the old file as it was. Default
	 * "false": the target is emptied and written in place. See
	 * setSafeOverwrite for what changes.
	 */
	public static final String PROP_SAFE_OVERWRITE = "safeOverwrite";
	/**
	 * Lets the shell's sudo (fsh) reach files on this server with the rights of another user. "true"
	 * (or yes or on) uses {@link #DEFAULT_ELEVATE_COMMAND}; any other text is the command the server
	 * runs, a program that speaks SFTP on its standard input and output; empty, "false", "no" or "off"
	 * (the default) does not allow it. See {@link #elevated()}.
	 */
	public static final String PROP_ELEVATE = "elevate";
	/**
	 * The password sudo asks for on the server, for {@link #PROP_ELEVATE}: the password or a reference to it
	 * (@keychain:..., @env:..., @prompt:). Empty (the default): the elevated connection first tries sudo
	 * without one and, if the server wants a password, asks for it (as @prompt: does) up to three times.
	 * It is sent to sudo -S on the server and kept only in memory, while the elevated connection lasts.
	 */
	public static final String PROP_ELEVATE_PASSWORD = "elevatePassword";
	/**
	 * What PROP_ELEVATE "true" runs: sudo without a password prompt, then the first sftp-server found where
	 * OpenSSH puts it (Debian and Ubuntu, Red Hat and Fedora, Arch, the BSDs).
	 */
	public static final String DEFAULT_ELEVATE_COMMAND = "sudo -n sh -c 'for f in /usr/lib/openssh/sftp-server "
			+"/usr/libexec/openssh/sftp-server /usr/lib/ssh/sftp-server /usr/libexec/sftp-server; do "
			+"[ -x \"$f\" ] && exec \"$f\"; done; echo \"sftp-server not found\" >&2; exit 127'";

	/**
	 * This code was taken from sun.nio.fs.UnixFileModeAttribute
	 */
	static final int S_IRUSR = 0000400;
	static final int S_IWUSR = 0000200;
	static final int S_IXUSR = 0000100;
	static final int S_IRGRP = 0000040;
	static final int S_IWGRP = 0000020;
	static final int S_IXGRP = 0000010;
	static final int S_IROTH = 0000004;
	static final int S_IWOTH = 0000002;
	static final int S_IXOTH = 0000001;

	static int toUnixMode(PosixFilePermission perm, int mode) {

		switch (perm) {
		case OWNER_READ :     mode |= S_IRUSR; break;
		case OWNER_WRITE :    mode |= S_IWUSR; break;
		case OWNER_EXECUTE :  mode |= S_IXUSR; break;
		case GROUP_READ :     mode |= S_IRGRP; break;
		case GROUP_WRITE :    mode |= S_IWGRP; break;
		case GROUP_EXECUTE :  mode |= S_IXGRP; break;
		case OTHERS_READ :    mode |= S_IROTH; break;
		case OTHERS_WRITE :   mode |= S_IWOTH; break;
		case OTHERS_EXECUTE : mode |= S_IXOTH; break;
		}

		return mode;
	}

	/**
	 * An SSH connection shared by every factory that connects with the same
	 * connection details, credentials and library (see getSessionKey()). All
	 * of them borrow SFTP channels from its pool: one channel must not be used
	 * by two threads at once, so each call or stream has one to itself.
	 */
	private static class SharedSession {
		final String key;
		final SshConnection connection;
		/** Number of factories holding this connection; guarded by 'sessions'. */
		int refs = 1;
		/** The SFTP channels, for calls and streams; closed with the connection. */
		final SftpChannelPool pool;
		/** The remote user (see whoAmI), worked out once per connection. */
		volatile FileSourceUser remoteUser;

		SharedSession(String key, SshConnection connection, int maxChannels, long channelWaitMs) {
			this.key = key;
			this.connection = connection;
			this.pool = new SftpChannelPool(connection, maxChannels, channelWaitMs);
		}
	}

	/** Open shared connections by key; all access is synchronized on the map. */
	private static final Map<String,SharedSession> sessions = new HashMap<>();
	/**
	 * Connects in progress, by key; guarded by 'sessions'. A factory that wants
	 * a connection with the same key waits for that one instead of making its own.
	 */
	private static final Map<String,CompletableFuture<SharedSession>> connecting = new HashMap<>();

	/** An SFTP call made on a channel borrowed for it; see sftp(). */
	public interface SftpOperation<T> {
		T run(SftpChannel sftp) throws IOException;
	}

	private String host;
	private String user;
	/** As set: a password or a reference to one (@keychain:...); see {@link #secret(String, String)}. */
	private String password;
	private String privateKeyFileName;
	private String sessionKey;
	/** As set: a pasted private key, or (as text) a reference to one. */
	private byte [] privateKey;
	/** Log in through ssh-agent ({@link #AUTH_AGENT}). */
	private boolean useAgent;
	private int port = DEFAULT_PORT;
	private String knownHosts;
	/** the key file and known_hosts as FileSources (a connection setting that is a FileSource, not a text); not saved */
	private us.bringardner.parley.files.FileSource privateKeySource;
	private us.bringardner.parley.files.FileSource knownHostsSource;
	private String strictHostKeyChecking = DEFAULT_STRICT_HOST_KEY_CHECKING;
	private int connectTimeout = DEFAULT_CONNECT_TIMEOUT;
	private int serverAliveInterval = DEFAULT_SERVER_ALIVE_INTERVAL;
	/** The provider's name, or null for the default (see SshProviders). */
	private String implementation;
	/** See PROP_ATTRIBUTE_CACHE_TTL; volatile because files read it from any thread. */
	private volatile long attributeCacheTtl = defaultAttributeCacheTtl();
	private int maxChannels = DEFAULT_MAX_CHANNELS;
	private long channelWaitTimeout = DEFAULT_CHANNEL_WAIT_TIMEOUT;
	private volatile boolean safeOverwrite;
	/** The command that starts SFTP with another user's rights, or null: not allowed (see PROP_ELEVATE). */
	private volatile String elevate;
	/** As set: the sudo password or a reference to it (see PROP_ELEVATE_PASSWORD). */
	private String elevatePassword;
	/** On an elevated factory: what the command's first line of input is (the sudo password and a newline), or null. */
	private transient byte[] elevatedInput;
	/** On an elevated factory: the elevate setting it was made from. */
	private transient String elevatedSource;
	/** The factory sudo uses, made by elevated(); not serialized. */
	private transient SftpFileSourceFactory elevatedFactory;
	/** On an elevated factory: the connection it runs its command over (the one of the factory it was made by). */
	private transient SharedSession elevatedOver;
	/** On an elevated factory: the command. */
	private transient String elevatedCommand;

	/**
	 * Holds the shared connection a factory has a reference to, apart from
	 * the factory, so that when a factory is garbage collected without
	 * disConnect() a Cleaner can still let go of the connection. (It used to
	 * stay open, with its reference count never reaching 0, until the JVM
	 * exited.) The connection isn't serialized: a deserialized factory starts
	 * disconnected.
	 */
	private static final class SessionLink implements Runnable, java.io.Serializable {
		private static final long serialVersionUID = 1L;
		/**
		 * The shared connection, or null. Changed only by connectImpl and
		 * disConnectImpl (which lock the factory) and the Cleaner (once the
		 * factory is unreachable); volatile so the rest can read it without the lock.
		 */
		transient volatile SharedSession session;

		/** The Cleaner's action: the factory is gone, so let go of its connection. */
		@Override
		public void run() {
			releaseSession(this);
		}
	}

	/** Lets go of the connections of factories that were never disconnected; one daemon thread. */
	private static final Cleaner CLEANER = Cleaner.create();

	private final SessionLink link = new SessionLink();
	{
		CLEANER.register(this, link);
	}

	/** A deserialized factory needs its own Cleaner registration; constructors and initializers don't run. */
	private void readObject(java.io.ObjectInputStream in) throws IOException, ClassNotFoundException {
		in.defaultReadObject();
		CLEANER.register(this, link);
	}

	// set lazily, possibly from several threads
	private volatile FileSource[] roots;
	private volatile FileSource currentDir;

	/**
	 * Bytes per random-access read or write. Each chunk is one round trip, so
	 * bigger is faster over a network; OpenSSH serves up to 256 KB per read.
	 * A server that sends less per read is asked again for the rest.
	 */
	public static final int DEFAULT_CHUNK_SIZE = 128*1024;
	private int chunkSize=defaultBufferSize();
	/** True once the size was set (setChunkSize, setBufferSize or PROP_BUFFER_SIZE), not just defaulted. */
	private boolean chunkSizeExplicit;

	/**
	 * Connect property for {@link #setBufferSize(int)}, the same value as the chunk size.
	 * <p>
	 * This is for programmers: it isn't in {@link #getConnectionSettings()}, so no dialog
	 * shows it (the forms carry properties they don't describe through unchanged), and
	 * {@link #getConnectProperties()} only has it when it was set, so saved connections
	 * keep following the default.
	 */
	public static final String PROP_BUFFER_SIZE = "bufferSize";
	/** System property with the JVM-wide default for PROP_BUFFER_SIZE. */
	public static final String SYSTEM_PROPERTY_BUFFER_SIZE = "parley.files.sftp.bufferSize";
	/** The smallest and largest size {@link #setBufferSize(int)} and PROP_BUFFER_SIZE accept. */
	public static final int MIN_BUFFER_SIZE = 1024;
	public static final int MAX_BUFFER_SIZE = 16*1024*1024;

	/**
	 * The default for new factories: the system property parley.files.sftp.bufferSize if it
	 * is a number (kept within MIN_BUFFER_SIZE and MAX_BUFFER_SIZE), otherwise
	 * DEFAULT_CHUNK_SIZE.
	 */
	public static int defaultBufferSize() {
		String v = System.getProperty(SYSTEM_PROPERTY_BUFFER_SIZE);
		if( v != null && !v.trim().isEmpty()) {
			try {
				return clampBufferSize(Long.parseLong(v.trim()));
			} catch (NumberFormatException e) {
				// a bad value uses the default
			}
		}
		return DEFAULT_CHUNK_SIZE;
	}

	/** @return size kept within {@link #MIN_BUFFER_SIZE} and {@link #MAX_BUFFER_SIZE} */
	static int clampBufferSize(long size) {
		return (int) Math.max(MIN_BUFFER_SIZE, Math.min(MAX_BUFFER_SIZE, size));
	}

	/** uid -> user name and gid -> group name, learned from directory listings. */
	private final Map<Long,String> userNames = new ConcurrentHashMap<>();
	private final Map<Long,String> groupNames = new ConcurrentHashMap<>();

	public SftpFileSourceFactory() {
		super();
	}

	public String getPrivateKeyFileName() {
		return privateKeyFileName;
	}
	public void setPrivateKeyFileName(String privateKeyFileName) {
		this.privateKeyFileName = privateKeyFileName;
	}
	public byte[] getPrivateKey() {
		return privateKey;
	}
	public void setPrivateKey(byte[] privateKey) {
		this.privateKey = privateKey;
	}



	public void setSessionKey(String sessionKey) {
		this.sessionKey = sessionKey;
	}
	public String getHost() {
		return host;
	}

	public void setHost(String host) {
		int idx = host.indexOf(':');
		if( idx > 0 ) {
			String tmp = host.substring(idx+1);
			int i = Integer.parseInt(tmp);
			if( i > 0 ) {
				setPort(i);
			}
			host = host.substring(0, idx);
		}

		this.host = host;
	}

	public String getUser() {
		return user;
	}

	public void setUser(String user) {
		this.user = user;
	}

	public String getPassword() {
		return password;
	}

	public void setPassword(String password) {
		this.password = password;
	}

	public int getPort() {
		return port;
	}

	public void setPort(int port) {
		this.port = port;
	}

	public String getKnownHosts() {
		return knownHosts;
	}

	/** Path of a known_hosts file; used when strict host key checking is "yes". */
	public void setKnownHosts(String knownHosts) {
		this.knownHosts = knownHosts;
	}

	public String getStrictHostKeyChecking() {
		return strictHostKeyChecking;
	}

	/**
	 * "yes" (the default) rejects servers whose host key isn't in the
	 * known_hosts file, or doesn't match it; the error says how to add it.
	 * "no" accepts any host key, which lets a server be impersonated. Null or
	 * empty means the default. (The default was "no" before batch 22.)
	 */
	public void setStrictHostKeyChecking(String value) {
		if( value == null || value.trim().isEmpty()) {
			value = DEFAULT_STRICT_HOST_KEY_CHECKING;
		}
		value = value.trim().toLowerCase();
		if( !value.equals("yes") && !value.equals("no")) {
			throw new IllegalArgumentException("strictHostKeyChecking must be yes or no, not "+value);
		}
		this.strictHostKeyChecking = value;
	}

	public int getConnectTimeout() {
		return connectTimeout;
	}

	/** Milliseconds to wait for the connection, handshake and channel opens (0 = forever). */
	public void setConnectTimeout(int connectTimeout) {
		this.connectTimeout = connectTimeout;
	}

	public int getMaxChannels() {
		return maxChannels;
	}

	/**
	 * Most channels open at once on the shared connection (see
	 * PROP_MAX_CHANNELS). Takes effect when a new connection is made. With 1,
	 * a call (stat, list...) waits until no stream is open.
	 *
	 * @throws IllegalArgumentException if less than 1
	 */
	public void setMaxChannels(int maxChannels) {
		if( maxChannels < 1 ) {
			throw new IllegalArgumentException("maxChannels must be at least 1, not "+maxChannels);
		}
		this.maxChannels = maxChannels;
	}

	public long getChannelWaitTimeout() {
		return channelWaitTimeout;
	}

	/**
	 * Milliseconds to wait for a free channel (see PROP_CHANNEL_WAIT_TIMEOUT).
	 * Takes effect when a new connection is made.
	 */
	public void setChannelWaitTimeout(long channelWaitTimeout) {
		this.channelWaitTimeout = channelWaitTimeout;
	}

	public boolean isSafeOverwrite() {
		return safeOverwrite;
	}

	/**
	 * true: an output stream that replaces a file (not append) writes to a
	 * temporary file in the same directory, named ".name.random.tmp", and
	 * renames it over the target when closed without an error. Until then
	 * readers see the old file; if anything fails, the temporary file is
	 * removed and the old file is left as it was. Atomic on OpenSSH
	 * (posix-rename); elsewhere the old file is removed just before the
	 * rename. What changes compared with writing in place:
	 * <ul>
	 * <li>it needs write permission on the directory, not just the file;</li>
	 * <li>the new file keeps the old one's permission bits, but its owner and
	 * group are the writer's, and hard links to the old file keep the old
	 * contents;</li>
	 * <li>writing through a symbolic link replaces the file it points to,
	 * and the link stays;</li>
	 * <li>a stream that's never closed leaves its temporary file behind.</li>
	 * </ul>
	 * Takes effect for streams opened afterwards.
	 */
	public void setSafeOverwrite(boolean safeOverwrite) {
		this.safeOverwrite = safeOverwrite;
	}

	/**
	 * The command that starts SFTP with another user's rights (see {@link #PROP_ELEVATE}), or null
	 * when that is not allowed on this connection.
	 */
	public String getElevate() {
		return elevate;
	}

	/**
	 * Allows (or not) reaching this server's files with another user's rights: see {@link #PROP_ELEVATE}
	 * for the values. Null, empty, "false", "no" and "off" turn it off. Takes effect for the next
	 * {@link #elevated()}; an elevated factory already made keeps the command it was made with.
	 */
	public void setElevate(String value) {
		String v = value == null ? "" : value.trim();
		if( v.isEmpty() || v.equalsIgnoreCase("false") || v.equalsIgnoreCase("no") || v.equalsIgnoreCase("off")) {
			elevate = null;
		} else if( v.equalsIgnoreCase("true") || v.equalsIgnoreCase("yes") || v.equalsIgnoreCase("on")) {
			elevate = DEFAULT_ELEVATE_COMMAND;
		} else {
			elevate = v;
		}
	}

	public String getElevatePassword() {
		return elevatePassword;
	}

	/** The password sudo asks for, or a reference to it; see {@link #PROP_ELEVATE_PASSWORD}. */
	public void setElevatePassword(String value) {
		elevatePassword = value == null || value.isEmpty() ? null : value;
	}

	/** Whether {@link #elevated()} can be used: the connection setting {@link #PROP_ELEVATE} allows it. */
	@Override
	public boolean isElevationAllowed() {
		return elevate != null;
	}

	/**
	 * A factory for the same server whose files are reached through the elevate command (see
	 * {@link #PROP_ELEVATE}), as the user that command runs as. It uses this factory's SSH
	 * connection (no second login, no password asked again) and opens its own SFTP channels, so
	 * nothing about this factory changes. It is made the first time and kept; it needs no
	 * disConnect(): it goes with this connection (and disConnect() on this factory closes its channels).
	 *
	 * @throws IOException if the setting does not allow it, the SSH library can't start SFTP with
	 *         a command, or the command can't start (sudo asks for a password, no sftp-server)
	 */
	@Override
	public synchronized SftpFileSourceFactory elevated() throws IOException {
		String command = elevate;
		if( command == null ) {
			throw new IOException("sudo is not allowed on "+getUser()+"@"+getHost()+":"+getPort()+": set "+PROP_ELEVATE+" in its connection settings");
		}
		SharedSession base = session();
		SftpFileSourceFactory f = elevatedFactory;
		if( f != null && f.elevatedOver == base && command.equals(f.elevatedSource) && f.isConnected()) {
			return f;
		}
		if( f != null ) {
			f.disConnect();
			elevatedFactory = null;
		}
		if( !base.connection.canRunSftpCommand()) {
			throw new IOException("sudo needs an SSH library that can start SFTP with a command, and "+getEffectiveImplementation()
					+" can't: use the parley library (set "+PROP_IMPLEMENTATION+"=parley)");
		}
		boolean withPassword = command.contains(SUDO_NO_PASSWORD);
		if( withPassword && elevatePassword != null ) {
			// (a password is set: no need to find out that the server wants one)
			char[] pw = secret(PROP_ELEVATE_PASSWORD, elevatePassword);
			try {
				if( sudoAccepts(base, pw)) {
					return startElevated(base, command, pw);
				}
			} finally {
				Arrays.fill(pw, '\0');
			}
			rejectedPassword(elevatePassword);
			throw new IOException("sudo: the "+PROP_ELEVATE_PASSWORD+" of "+getUser()+"@"+getHost()+" was not accepted");
		}
		try {
			return startElevated(base, command, null);
		} catch (IOException e) {
			if( !withPassword || !sudoWantsPassword(base)) {
				throw e;
			}
		}
		// the server's sudo wants a password: ask, as sudo does, up to three times
		String ask = "@prompt:Password for sudo on "+getUser()+"@"+getHost();
		for( int attempt = 0; attempt < 3; attempt++ ) {
			char[] pw = secret(PROP_ELEVATE_PASSWORD, ask);
			try {
				if( sudoAccepts(base, pw)) {
					return startElevated(base, command, pw);
				}
			} finally {
				Arrays.fill(pw, '\0');
			}
			// (dropped, so the next question is asked and not answered from before)
			rejectedPassword(ask);
		}
		throw new IOException("sudo: 3 incorrect password attempts on "+getUser()+"@"+getHost());
	}

	/** Tells the provider of a password reference that the password it gave was not accepted, so a prompt asks again. */
	private void rejectedPassword(String value) {
		Properties p = getConnectProperties();
		us.bringardner.parley.files.credentials.CredentialRef.parse(value).ifPresent(ref ->
				us.bringardner.parley.files.credentials.Credentials.rejected(ref,
						new us.bringardner.parley.files.credentials.CredentialRequest(getTypeId(), PROP_ELEVATE_PASSWORD,
								p == null ? null : p.getProperty("host"), p == null ? null : p.getProperty("user"))));
	}

	/**
	 * Whether the server's sudo takes this password (sudo -S -v, which ends at once if it does not: sudo -S keeps
	 * reading more tries from the same input, which on the SFTP channel would be the SFTP traffic).
	 *
	 * @return true if it does, false if it says the password is wrong
	 * @throws IOException with what sudo says, if it fails for another reason (not in sudoers, needs a tty, ...)
	 */
	private static boolean sudoAccepts(SharedSession base, char[] password) throws IOException {
		java.nio.ByteBuffer bytes = StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(password));
		byte[] input = new byte[bytes.remaining()+1];
		bytes.get(input, 0, input.length-1);
		input[input.length-1] = '\n';
		SshConnection.ExecResult r;
		try {
			r = base.connection.exec(SUDO_FROM_INPUT+" -v", input, 20000);
		} finally {
			Arrays.fill(input, (byte) 0);
		}
		if( r.getExitStatus() == 0 ) {
			return true;
		}
		String said = (r.getStderr()+"\n"+r.getStdout()).trim();
		String low = said.toLowerCase(java.util.Locale.ROOT);
		if( said.isEmpty() || low.contains("incorrect password") || low.contains("sorry, try again") ) {
			return false;
		}
		// (not a wrong password: say what the server said, so it is not mistaken for one)
		throw new IOException("sudo on the server: "+(said.length() > 300 ? said.substring(0, 300) : said).replace('\n', ' '));
	}

	/** What the elevate command has in place of the password option: sudo -n never asks. */
	private static final String SUDO_NO_PASSWORD = "sudo -n";
	/** What sudo reads the password with, from standard input, with no prompt. */
	private static final String SUDO_FROM_INPUT = "sudo -S -p ''";

	private SftpFileSourceFactory startElevated(SharedSession base, String command, char[] password) throws IOException {
		String run = command;
		byte[] input = null;
		if( password != null ) {
			run = command.replace(SUDO_NO_PASSWORD, SUDO_FROM_INPUT);
			java.nio.ByteBuffer bytes = StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(password));
			input = new byte[bytes.remaining()+1];
			bytes.get(input, 0, input.length-1);
			input[input.length-1] = '\n';
		}
		SftpFileSourceFactory f = (SftpFileSourceFactory) createThreadSafeCopy();
		f.elevate = null;
		f.elevatedOver = base;
		f.elevatedCommand = run;
		f.elevatedSource = command;
		f.elevatedInput = input;
		try {
			f.connect();
		} catch (IOException | RuntimeException e) {
			f.clearElevatedInput();
			throw e;
		}
		elevatedFactory = f;
		return f;
	}

	private void clearElevatedInput() {
		byte[] in = elevatedInput;
		elevatedInput = null;
		if( in != null ) {
			Arrays.fill(in, (byte) 0);
		}
	}

	/** Whether the server's sudo says it needs a password (a quick check, after sudo -n failed). */
	private static boolean sudoWantsPassword(SharedSession base) {
		try {
			SshConnection.ExecResult r = base.connection.exec("sudo -n true 2>&1", 15000);
			return r.getExitStatus() != 0 && (r.getStdout()+r.getStderr()).contains("password is required");
		} catch (IOException | RuntimeException e) {
			return false;
		}
	}

	/** Runs SFTP on another connection's SSH connection, by a command; closing it leaves that connection open. */
	private static final class ElevatedConnection implements SshConnection {
		private final SshConnection base;
		private final String command;
		private final byte[] input;

		ElevatedConnection(SshConnection base, String command, byte[] input) {
			this.base = base;
			this.command = command;
			this.input = input;
		}

		@Override
		public boolean isConnected() {
			return base.isConnected();
		}

		@Override
		public SftpChannel openSftp() throws IOException {
			return input == null ? base.openSftp(command) : base.openSftp(command, input);
		}

		@Override
		public ExecResult exec(String cmd, long timeoutMs) throws IOException {
			return base.exec(cmd, timeoutMs);
		}

		@Override
		public void close() {
			// (the connection belongs to the factory this one was made by)
		}
	}

	public int getServerAliveInterval() {
		return serverAliveInterval;
	}

	/** Milliseconds between keepalive messages on an idle connection (0 = none). */
	public void setServerAliveInterval(int serverAliveInterval) {
		this.serverAliveInterval = serverAliveInterval;
	}

	/**
	 * The JVM-wide default for the attribute cache time: the system property
	 * parley.files.sftp.attributeCacheTtl if it's a duration (or -1), otherwise 2s.
	 */
	public static long defaultAttributeCacheTtl() {
		String v = System.getProperty(SYSTEM_PROPERTY_ATTRIBUTE_CACHE_TTL);
		if( v != null && !v.trim().isEmpty()) {
			try {
				return parseTtl(v);
			} catch (IllegalArgumentException e) {
				// ignore a bad value and use the default
			}
		}
		return DEFAULT_ATTRIBUTE_CACHE_TTL;
	}

	/** An attribute cache time: a duration, or a negative number (-1) for until refresh() */
	static long parseTtl(String v) {
		String t = v.trim();
		if( t.startsWith("-") ) {
			return -1;
		}
		return us.bringardner.parley.core.util.Durations.parse(t);
	}

	static String formatTtl(long ttl) {
		return ttl < 0 ? "-1" : us.bringardner.parley.core.util.Durations.format(ttl);
	}

	/** A duration connection setting in ms, or def when it isn't set */
	private static long duration(Properties p, String key, long def) {
		String v = p.getProperty(key);
		return v == null || v.trim().isEmpty() ? def : us.bringardner.parley.core.util.Durations.parse(v);
	}

	/**
	 * Milliseconds a file's cached attributes (exists, size, times, type,
	 * owner) are trusted before the server is asked again.
	 */
	public long getAttributeCacheTtl() {
		return attributeCacheTtl;
	}

	/**
	 * Sets how long a file's attributes are trusted, in milliseconds. 0 asks
	 * the server every time (exactly like java.io.File); a negative value
	 * keeps them until refresh() or a change made through the same object.
	 * Takes effect immediately, for files already created too. Directory
	 * listings are never cached, whatever this is set to.
	 */
	public void setAttributeCacheTtl(long millis) {
		this.attributeCacheTtl = millis;
	}

	/** The configured SSH provider's name, or null for the default. */
	public String getImplementation() {
		return implementation;
	}

	/**
	 * Chooses the SSH provider by name ("parley", "jsch", "mina", or another on the class
	 * path). Null or empty uses the default (see SshProviders). Takes effect on the next
	 * connect, which fails if no provider of that name is on the class path.
	 */
	public void setImplementation(String implementation) {
		this.implementation = implementation == null || implementation.trim().isEmpty()
				? null : SshProviders.canonicalName(implementation);
	}

	/**
	 * The provider that will be used: the configured one, else the default.
	 * @throws IllegalStateException when none is configured and none can be chosen (see SshProviders.defaultName())
	 */
	public String getEffectiveImplementation() {
		return implementation != null ? implementation : SshProviders.defaultName();
	}

	/** "" (the default) and the providers on the class path, for the settings form. */
	private static String[] providerChoices() {
		List<String> ret = new ArrayList<>();
		ret.add("");
		ret.addAll(SshProviders.available().keySet());
		return ret.toArray(new String[0]);
	}

	/** The provider to connect with; problems choosing it are IOExceptions that say what to do. */
	private SshProvider provider() throws IOException {
		try {
			return SshProviders.get(getEffectiveImplementation());
		} catch (IllegalArgumentException | IllegalStateException e) {
			throw new IOException(e.getMessage(), e);
		}
	}

	/** The shared connection, connecting first if needed. */
	private SharedSession session() throws IOException {
		SharedSession s = link.session;
		if( s == null || !s.connection.isConnected()) {
			connect();
			s = link.session;
			if( s == null ) {
				throw new IOException("Not connected to "+getUser()+"@"+getHost()+":"+getPort());
			}
		}
		return s;
	}

	/** The SSH connection this factory uses, connecting first if needed. */
	SshConnection getConnection() throws IOException {
		return session().connection;
	}

	/**
	 * An SFTP channel for one stream or file, from the shared connection's
	 * pool. Closing it gives it back to the pool (see PooledSftpChannel).
	 * Connects first if needed; waits if all channels are in use.
	 */
	SftpChannel openSftp() throws IOException {
		return channelPool().borrow(SftpChannelPool.Use.STREAM);
	}

	/** The shared connection's channel pool, connecting first if needed. */
	SftpChannelPool channelPool() throws IOException {
		return session().pool;
	}


	/**
	 * Runs one SFTP call on a channel borrowed from the shared connection's
	 * pool, given back when the call returns. Calls from different threads
	 * run at the same time, each on its own channel. (They used to share the
	 * factory's one channel, one at a time.) Connects first if needed.
	 * <p>
	 * 'op' should make its requests and return: a stream or file it opens on
	 * the channel stops working when it returns. Use the FileSource streams.
	 */
	/** What the provider says of createNew with this server, once known. */
	private volatile Boolean createNewAtomic;

	/**
	 * Whether createNewFile is atomic with this server and provider ({@link SftpChannel#createNewIsAtomic()}),
	 * asked once; false (not promised) if the server can't be asked.
	 * @since 1.1.0
	 */
	public boolean createNewIsAtomic() {
		Boolean b = createNewAtomic;
		if( b == null ) {
			try {
				b = sftp(SftpChannel::createNewIsAtomic);
				createNewAtomic = b;
			} catch (IOException | RuntimeException e) {
				return false; // not known now: not promised (asked again next time)
			}
		}
		return b;
	}

	public <T> T sftp(SftpOperation<T> op) throws IOException {
		try (SftpChannel c = channelPool().borrow(SftpChannelPool.Use.CALL)) {
			return op.run(c);
		}
	}

	/**
	 * Like sftp(), for calls that only read (stat, list, readlink, ...): if
	 * the call fails because its channel or the connection died during it,
	 * this tries once more on another channel, reconnecting if needed. A
	 * missing file, a refused permission or any other answer from the server
	 * isn't retried. Changes (mkdir, rename, ...) aren't retried either: the
	 * first attempt may have happened before the connection dropped.
	 */
	<T> T sftpReadOnly(SftpOperation<T> op) throws IOException {
		IOException first = null;
		for (int attempt = 0; ; attempt++) {
			SftpChannel c = channelPool().borrow(SftpChannelPool.Use.CALL);
			try {
				return op.run(c);
			} catch (NoSuchFileException | AccessDeniedException e) {
				throw e;
			} catch (IOException e) {
				// checked before close(), which gives a failed channel back closed
				boolean lost = !c.isOpen() || !isConnected();
				if( !lost || attempt > 0 ) {
					if( first != null ) {
						e.addSuppressed(first);
					}
					throw e;   // the server answered, or it failed twice
				}
				logDebug("SFTP channel lost during a call, trying again: "+e);
				first = e;
			} finally {
				c.close();
			}
		}
	}


	public FileSource createFileSource(String path) throws IOException {
		connect();


		if( getCurrentDirectory() != null && !path.startsWith("/")) {
			FileSource file = getCurrentDirectory();
			return file.getChild(path);
		}

		return new SftpFileSource(this, path);
	}

	public void setRoot(String path) {

	}

	@Override
	public FileSource[] listRoots() throws IOException {
		if( roots == null ) {
			roots =new FileSource[1] ;
			roots[0] = createFileSource("/");
		}

		return roots;
	}


	@Override
	public boolean isVersionSupported() {
		return false;
	}


	@Override
	public String getTypeId() {
		return FACTORY_ID;
	}

	@Override
	public boolean isConnected() {
		SharedSession s = link.session;
		return s != null && s.connection.isConnected();
	}

	/**
	 * Factories with the same key share one SSH connection. Unless a key was
	 * set explicitly, it covers the connection details, the SSH library and a
	 * hash of the credentials, so a factory with different (or wrong)
	 * credentials never reuses another factory's logged-in connection.
	 */
	public String getSessionKey() {
		String ret = sessionKey;
		if( ret == null || ret.isEmpty()) {
			ret = getUser()+"@"+getHost()+":"+getPort()+"#"+credentialHash();
		}

		return ret;
	}

	private String credentialHash() {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			for(String part : new String[] {password, privateKeyFileName, String.valueOf(privateKeySource), knownHosts, String.valueOf(knownHostsSource), strictHostKeyChecking, getEffectiveImplementation(), useAgent ? AUTH_AGENT : ""}) {
				md.update((part == null ? "\0" : part).getBytes(StandardCharsets.UTF_8));
				md.update((byte)0);
			}
			if( privateKey != null ) {
				md.update(privateKey);
			}
			return Hex.encode(md.digest(), 0, 8, false, null);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);   // SHA-256 is always available
		}
	}

	@Override
	protected synchronized boolean connectImpl() throws IOException {
		if( isConnected()) {
			return true;
		}
		// no connection yet, or ours has died: drop it and get a live one
		releaseSession(link);
		SharedSession s = elevatedOver != null
				? new SharedSession(getSessionKey()+"#elevated", new ElevatedConnection(elevatedOver.connection, elevatedCommand, elevatedInput), maxChannels, channelWaitTimeout)
				: acquireSession();
		try {
			// Check that SFTP works now, not on first use; the channel stays
			// in the pool for that first use.
			s.pool.borrow(SftpChannelPool.Use.CALL).close();
		} catch (IOException | RuntimeException e) {
			link.session = s;
			releaseSession(link);
			throw e;
		}
		link.session = s;
		return true;
	}

	/**
	 * Reuses a live connection with the same key, or connects a new one.
	 * <p>
	 * The connect itself (TCP, handshake and login, up to connectTimeout)
	 * happens without the 'sessions' lock; it used to be held throughout, so
	 * one slow or unreachable server held up every factory in the JVM. A
	 * factory that asks for a key already being connected waits for that
	 * connect and shares the result, failure included: the key covers the
	 * credentials, so trying again at once would fail the same way.
	 */
	private SharedSession acquireSession() throws IOException {
		String key = getSessionKey();
		CompletableFuture<SharedSession> pending;
		boolean mine = false;
		synchronized (sessions) {
			SharedSession s = sessions.get(key);
			if( s != null && s.connection.isConnected()) {
				s.refs++;
				return s;
			}
			pending = connecting.get(key);
			if( pending == null ) {
				pending = new CompletableFuture<>();
				connecting.put(key, pending);
				mine = true;
			}
		}
		if( mine ) {
			return connectSession(key, pending);
		}

		SharedSession s = await(pending);
		synchronized (sessions) {
			// refs is 0 once the connecting factory has let go of it again
			if( s.refs > 0 && s.connection.isConnected()) {
				s.refs++;
				return s;
			}
		}
		return acquireSession();   // gone already; connect again
	}

	/** Connects for 'key' and hands the result to everyone waiting on 'pending'. */
	private SharedSession connectSession(String key, CompletableFuture<SharedSession> pending) throws IOException {
		SharedSession s;
		try {
			SshProvider provider = provider();
			logDebug("Connecting to "+getUser()+"@"+getHost()+":"+getPort()+" with "+provider.getName());
			SshSettings settings = settings();
			try {
				s = new SharedSession(key, provider.connect(settings), maxChannels, channelWaitTimeout);   // refs = 1: this factory's
			} finally {
				// the connection is logged in (or failed): the key copy isn't needed any more
				if( settings.getPrivateKey() != null ) {
					Arrays.fill(settings.getPrivateKey(), (byte) 0);
				}
				settings.setPassword(null);
			}
		} catch (IOException | RuntimeException | Error e) {
			synchronized (sessions) {
				connecting.remove(key);
			}
			pending.completeExceptionally(e);
			throw e;
		}
		synchronized (sessions) {
			connecting.remove(key);
			// replaces a dead connection, if there was one; its holders still release it
			sessions.put(key, s);
		}
		pending.complete(s);
		return s;
	}

	/**
	 * Waits for another factory's connect. It has its own time limits
	 * (connectTimeout), so this needs none.
	 */
	private SharedSession await(CompletableFuture<SharedSession> pending) throws IOException {
		try {
			return pending.get();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while waiting to connect to "+getUser()+"@"+getHost()+":"+getPort());
		} catch (ExecutionException e) {
			Throwable cause = e.getCause();
			if( cause instanceof RuntimeException ) {
				throw (RuntimeException) cause;
			}
			if( cause instanceof Error ) {
				throw (Error) cause;
			}
			throw new IOException(cause.getMessage(), cause);
		}
	}

	/**
	 * The settings for one login. The password and a pasted key may be references
	 * (@keychain:...): they are resolved here, inside connect(), and the key is a copy the
	 * caller zeroes after the login.
	 */
	private SshSettings settings() throws IOException {
		// a key file setting that is a filesource: URL (picked in a connection dialog on another file system)
		us.bringardner.parley.files.FileSource keySource = privateKeySource;
		boolean keyIsUrl = keySource == null && FileSourceFactory.isUrl(privateKeyFileName);
		if( keyIsUrl ) {
			keySource = FileSourceFactory.getDefaultFactory().resolve(privateKeyFileName);
		}
		if( (keySource != null || knownHostsSource != null)
				&& !SshProviders.PARLEY.equals(SshProviders.get(getEffectiveImplementation()).getName()) ) {
			// (a library that takes only a path would quietly use another file: ~/.ssh/known_hosts, say)
			throw new IOException("A key file or known_hosts that is a FileSource needs implementation="+SshProviders.PARLEY
					+" (the "+getEffectiveImplementation()+" library reads only paths of the local disk)");
		}
		SshSettings s = new SshSettings();
		s.setHost(getHost());
		s.setPort(getPort());
		s.setUser(getUser());
		s.setUseAgent(useAgent);
		if( !useAgent ) {
			if( password != null && !password.isEmpty()) {
				char[] pw = secret(PROP_PASSWORD, password);
				s.setPassword(new String(pw));
				Arrays.fill(pw, '\0');
			} else {
				s.setPassword(password);
			}
			s.setPrivateKey(resolvePrivateKey());
		}
		s.setPrivateKeyFile(keyIsUrl ? null : privateKeyFileName);
		s.setKnownHosts(knownHosts);
		s.setPrivateKeySource(keySource);
		s.setKnownHostsSource(knownHostsSource);
		s.setStrictHostKeyChecking("yes".equals(strictHostKeyChecking));
		s.setConnectTimeoutMs(connectTimeout);
		s.setServerAliveIntervalMs(serverAliveInterval);
		return s;
	}

	/**
	 * Drops this factory's reference; the last factory to let go closes the
	 * connection. The closing happens after the 'sessions' lock is let go:
	 * MINA waits up to 10 s for the server to confirm each channel's close,
	 * which used to hold up every factory in the JVM.
	 */
	private static void releaseSession(SessionLink link) {
		SharedSession s = link.session;
		link.session = null;
		if( s == null ) {
			return;
		}
		boolean last;
		synchronized (sessions) {
			last = --s.refs <= 0;
			if( last && sessions.get(s.key) == s ) {
				sessions.remove(s.key);
			}
		}
		if( last ) {
			try {
				s.pool.close();
			} finally {
				s.connection.close();
			}
		}
	}

	/** A copy of the pasted private key, with a reference resolved; null if there is none. */
	private byte[] resolvePrivateKey() throws IOException {
		if( privateKey == null ) {
			return null;
		}
		String text = new String(privateKey, StandardCharsets.UTF_8);
		if( !CredentialRef.isReference(text)) {
			return privateKey.clone();
		}
		char[] key = secret(PROP_PRIVATE_KEY, text);
		try {
			java.nio.ByteBuffer bb = StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(key));
			byte[] ret = Arrays.copyOfRange(bb.array(), bb.position(), bb.limit());
			Arrays.fill(bb.array(), (byte) 0);
			return ret;
		} finally {
			Arrays.fill(key, '\0');
		}
	}

	/** Whether this factory logs in through ssh-agent. */
	public boolean isUseAgent() {
		return useAgent;
	}

	/** Logs in through ssh-agent ({@link #AUTH_AGENT}) instead of a password or key. */
	public void setUseAgent(boolean useAgent) {
		this.useAgent = useAgent;
	}

	/** How this factory logs in: ssh-agent if chosen, else from the credentials it has: a pasted key, else a key file, else a password. */
	public String getAuth() {
		if( useAgent ) {
			return AUTH_AGENT;
		}
		return privateKey != null ? AUTH_KEY : privateKeyFileName != null ? AUTH_KEY_FILE : AUTH_PASSWORD;
	}

	@Override
	public List<ConnectionSetting> getConnectionSettings() {
		return List.of(
				ConnectionSetting.text(PROP_HOST, "Host").asRequired(),
				ConnectionSetting.integer(PROP_PORT, "Port", 1L, 65535L).withDefault(""+DEFAULT_PORT).asRequired(),
				ConnectionSetting.text(PROP_USER, "User").asRequired(),
				ConnectionSetting.choice(PROP_AUTH, "Log in with", AUTH_PASSWORD, AUTH_KEY_FILE, AUTH_KEY, AUTH_AGENT),
				ConnectionSetting.secret(PROP_PASSWORD, "Password").visibleWhen(PROP_AUTH, AUTH_PASSWORD),
				ConnectionSetting.localFile(PROP_PRIVATE_KEY_FILE_NAME, "Private key file").asRequired()
					.withDescription("An OpenSSH or PEM private key file").visibleWhen(PROP_AUTH, AUTH_KEY_FILE),
				ConnectionSetting.multilineSecret(PROP_PRIVATE_KEY, "Private key").asRequired()
					.withDescription("Paste a private key here, in PEM or OpenSSH format").visibleWhen(PROP_AUTH, AUTH_KEY),
				ConnectionSetting.durationOrMinusOne(PROP_ATTRIBUTE_CACHE_TTL, "Cache file details for")
					.withDefault(formatTtl(defaultAttributeCacheTtl()))
					.withDescription("A duration (2s); 0 = always ask the server, -1 = until refresh"),
				ConnectionSetting.localFile(PROP_KNOWN_HOSTS, "Known hosts file").asAdvanced()
					.withDescription("Server keys to trust; empty for ~/.ssh/known_hosts"),
				ConnectionSetting.choice(PROP_STRICT_HOST_KEY_CHECKING, "Check the server's key", "yes", "no").asAdvanced()
					.withDefault(DEFAULT_STRICT_HOST_KEY_CHECKING)
					.withDescription("no accepts any server, which lets one be impersonated"),
				ConnectionSetting.duration(PROP_CONNECT_TIMEOUT, "Connect timeout").asAdvanced()
					.withDefault(us.bringardner.parley.core.util.Durations.format(DEFAULT_CONNECT_TIMEOUT)),
				ConnectionSetting.duration(PROP_SERVER_ALIVE_INTERVAL, "Keep-alive interval").asAdvanced()
					.withDefault(us.bringardner.parley.core.util.Durations.format(DEFAULT_SERVER_ALIVE_INTERVAL)),
				ConnectionSetting.choice(PROP_IMPLEMENTATION, "SSH library", providerChoices())
					.asAdvanced().withDefault("")
					.withDescription("The SSH provider: one on the class path. Empty: the system property"
							+" parley.files.sftp.implementation, else parley if it is there, else the only one there"),
				ConnectionSetting.integer(PROP_MAX_CHANNELS, "Most channels at once", 1L, null).asAdvanced()
					.withDefault(""+DEFAULT_MAX_CHANNELS)
					.withDescription("Servers limit these: OpenSSH allows 10 per connection"),
				ConnectionSetting.duration(PROP_CHANNEL_WAIT_TIMEOUT, "Wait for a channel").asAdvanced()
					.withDefault(us.bringardner.parley.core.util.Durations.format(DEFAULT_CHANNEL_WAIT_TIMEOUT)),
				ConnectionSetting.bool(PROP_SAFE_OVERWRITE, "Write through a temporary file").asAdvanced()
					.withDescription("A failed write then leaves the old file as it was"),
				ConnectionSetting.text(PROP_ELEVATE, "Allow sudo").asAdvanced().withDefault("")
					.withDescription("true lets fsh's sudo reach files as root (sudo -n sftp-server on the server, which needs"
							+" passwordless sudo and the parley SSH library); or the command to run; empty: not allowed"),
				ConnectionSetting.secret(PROP_ELEVATE_PASSWORD, "Sudo password").asAdvanced()
					.withDescription("For Allow sudo when the server's sudo wants a password: the password or a reference (@keychain:...)."
							+" Empty: asked for when needed"),
				ConnectionSetting.hidden(PROP_SESSION_KEY));
	}

	@Override
	protected synchronized void disConnectImpl() {
		// safe to call twice: the second call finds link.session == null
		SftpFileSourceFactory e = elevatedFactory;
		elevatedFactory = null;
		if( e != null ) {
			try {
				e.disConnect();
			} catch (IOException | RuntimeException x) {
				logDebug("Closing the elevated connection: "+x);
			}
		}
		releaseSession(link);
		clearElevatedInput();
	}

	@Override
	public FileSourceFactory createThreadSafeCopy() {
		// The copy shares the SSH connection (same key) and its channels. (Every
		// factory can be used from several threads now; copies are still made.)
		SftpFileSourceFactory ret = new SftpFileSourceFactory();
		ret.host = host;
		ret.user = user;
		ret.password = password;
		ret.port = port;
		ret.privateKeyFileName = privateKeyFileName;
		ret.privateKey = privateKey;
		ret.useAgent = useAgent;
		ret.sessionKey = sessionKey;
		ret.knownHosts = knownHosts;
		ret.privateKeySource = privateKeySource;
		ret.knownHostsSource = knownHostsSource;
		ret.strictHostKeyChecking = strictHostKeyChecking;
		ret.connectTimeout = connectTimeout;
		ret.serverAliveInterval = serverAliveInterval;
		ret.implementation = implementation;
		ret.attributeCacheTtl = attributeCacheTtl;
		ret.chunkSize = chunkSize;
		ret.chunkSizeExplicit = chunkSizeExplicit;
		ret.maxChannels = maxChannels;
		ret.channelWaitTimeout = channelWaitTimeout;
		ret.safeOverwrite = safeOverwrite;
		ret.elevate = elevate;
		ret.elevatePassword = elevatePassword;
		// (a copy of an elevated factory stays elevated: it must not log in without the rights)
		ret.elevatedOver = elevatedOver;
		ret.elevatedCommand = elevatedCommand;
		ret.elevatedSource = elevatedSource;
		ret.elevatedInput = elevatedInput;

		return ret;
	}

	/**
	 * The same server account: same host (ignoring case), port and user. Paths from
	 * such factories name the same files, so isChildOfMine can compare them.
	 */
	@Override
	public boolean isSameFileSystem(FileSourceFactory other) {
		if( other == this ) {
			return true;
		}
		if( !(other instanceof SftpFileSourceFactory)) {
			return false;
		}
		SftpFileSourceFactory o = (SftpFileSourceFactory) other;
		String h1 = getHost(), h2 = o.getHost();
		return getPort() == o.getPort()
				&& (h1 == null ? h2 == null : h1.equalsIgnoreCase(h2))
				&& java.util.Objects.equals(getUser(), o.getUser());
	}

	/**
	 * The password and the private key (the key text itself) are credentials, and the
	 * session key by default carries a hash of them (see getSessionKey()). identityFile
	 * and knownHosts are file paths, not secrets.
	 */
	@Override
	public boolean isSecretProperty(String name) {
		return PROP_PASSWORD.equals(name) || PROP_ELEVATE_PASSWORD.equals(name) || PROP_PRIVATE_KEY.equals(name) || PROP_SESSION_KEY.equals(name);
	}

	@Override
	public Properties getConnectProperties() {
		Properties ret = new Properties();
		ret.setProperty(PROP_USER, user == null ? "":user);
		ret.setProperty(PROP_PASSWORD, password == null ? "":password);
		ret.setProperty(PROP_HOST, host == null ? "":host);
		ret.setProperty(PROP_PORT, port <=0 ? ""+DEFAULT_PORT:""+port);
		ret.setProperty(PROP_PRIVATE_KEY_FILE_NAME, privateKeyFileName == null ? "":privateKeyFileName);
		ret.setProperty(PROP_PRIVATE_KEY, privateKey == null ? "":new String(privateKey, StandardCharsets.UTF_8));
		ret.setProperty(PROP_AUTH, getAuth());
		ret.setProperty(PROP_SESSION_KEY, sessionKey == null ? "":sessionKey);
		ret.setProperty(PROP_KNOWN_HOSTS, knownHosts == null ? "":knownHosts);
		ret.setProperty(PROP_STRICT_HOST_KEY_CHECKING, strictHostKeyChecking);
		ret.setProperty(PROP_CONNECT_TIMEOUT, us.bringardner.parley.core.util.Durations.format(Math.max(0, connectTimeout)));
		ret.setProperty(PROP_SERVER_ALIVE_INTERVAL, us.bringardner.parley.core.util.Durations.format(Math.max(0, serverAliveInterval)));
		ret.setProperty(PROP_IMPLEMENTATION, implementation == null ? "":implementation);
		ret.setProperty(PROP_ATTRIBUTE_CACHE_TTL, formatTtl(attributeCacheTtl));
		ret.setProperty(PROP_MAX_CHANNELS, ""+maxChannels);
		ret.setProperty(PROP_CHANNEL_WAIT_TIMEOUT, us.bringardner.parley.core.util.Durations.format(Math.max(0, channelWaitTimeout)));
		ret.setProperty(PROP_SAFE_OVERWRITE, ""+safeOverwrite);
		ret.setProperty(PROP_ELEVATE_PASSWORD, elevatePassword == null ? "" : elevatePassword);
		ret.setProperty(PROP_ELEVATE, elevate == null ? "" : elevate.equals(DEFAULT_ELEVATE_COMMAND) ? "true" : elevate);
		if( chunkSizeExplicit ) {
			ret.setProperty(PROP_BUFFER_SIZE, ""+chunkSize);
		}

		return ret;
	}



	@Override
	public void setConnectionProperties(URL url) {
		//  sftp://user:password@host:port/path

		String auth = url.getAuthority();



		if( auth == null ) {
			synchronized (sessions) {
				// if we have a session key, connect will be ok.
				if( sessions.size() > 0 && (sessionKey == null || sessionKey.isEmpty())) {
					if( sessions.size() > 1) {
						throw new RuntimeException("URL has no authority and there are too many open sessions to pick from");
					}
					sessionKey = sessions.keySet().iterator().next();
				}
			}
		} else {
			// user[:password]@host[:port]; the host starts after the LAST '@',
			// and the password after the FIRST ':' of the user part, so a raw
			// '@' or ':' in a password still works.
			int at = auth.lastIndexOf('@');
			if( at >= 0 ) {
				String userInfo = auth.substring(0, at);
				auth = auth.substring(at+1);
				int colon = userInfo.indexOf(':');
				if( colon >= 0 ) {
					setUser(decode(userInfo.substring(0, colon)));
					setPassword(decode(userInfo.substring(colon+1)));
				} else {
					setUser(decode(userInfo));
				}
			}
			// now only host & port left
			String parts[] = auth.split("[:]");
			setHost(parts[0]);
			if( parts.length>1) {
				setPort(Integer.parseInt(parts[1]));
			}
		}
	}

	/**
	 * Percent-decodes one part of a URL, so "me%40corp" is "me@corp". A '+'
	 * stays a '+': it only means a space in HTML form data, not in URLs.
	 */
	static String decode(String s) {
		try {
			return java.net.URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8.name());
		} catch (java.io.UnsupportedEncodingException | IllegalArgumentException e) {
			return s;   // not valid percent-encoding: use it as it is
		}
	}

	@Override
	public void setConnectionProperties(Properties p) {
		String h = p.getProperty(PROP_HOST,getHost());
		if( h != null ) {
			setHost(h);
		}
		setPort(Integer.parseInt(p.getProperty(PROP_PORT,""+getPort())));
		setUser(p.getProperty(PROP_USER,getUser()));
		setPassword(p.getProperty(PROP_PASSWORD,getPassword()));
		// Only settings present in 'p' change; an empty value clears one. (These
		// two used to be cleared whenever they were missing, so changing any
		// one setting forgot the key.)
		if( p.containsKey(PROP_PRIVATE_KEY_FILE_NAME)) {
			// (a value that is a FileSource, not a text, names a file of any file system)
			Object value = p.get(PROP_PRIVATE_KEY_FILE_NAME);
			privateKeySource = value instanceof us.bringardner.parley.files.FileSource ? (us.bringardner.parley.files.FileSource) value : null;
			String file = privateKeySource != null ? privateKeySource.getAbsolutePath() : p.getProperty(PROP_PRIVATE_KEY_FILE_NAME);
			// (the name of a FileSource is its path in its own file system, so a saved connection keeps it)
			privateKeyFileName = file == null || file.isEmpty() ? null : file;
		}
		if( p.containsKey(PROP_PRIVATE_KEY)) {
			String key = p.getProperty(PROP_PRIVATE_KEY);
			privateKey = key == null || key.isEmpty() ? null : key.getBytes(StandardCharsets.UTF_8);
		}
		if( p.containsKey(PROP_AUTH)) {
			useAgent = AUTH_AGENT.equalsIgnoreCase(p.getProperty(PROP_AUTH, "").trim());
		}
		// getConnectProperties() writes the session key, but it used to be
		// ignored here, so a key set through properties never took effect
		if( p.containsKey(PROP_SESSION_KEY)) {
			String key = p.getProperty(PROP_SESSION_KEY);
			sessionKey = key == null || key.isEmpty() ? null : key;
		}
		if( p.get(PROP_KNOWN_HOSTS) instanceof us.bringardner.parley.files.FileSource ) {
			knownHostsSource = (us.bringardner.parley.files.FileSource) p.get(PROP_KNOWN_HOSTS);
			knownHosts = knownHostsSource.getAbsolutePath();
		} else {
			if( p.containsKey(PROP_KNOWN_HOSTS) ) {
				knownHostsSource = null;
			}
			String kh = p.getProperty(PROP_KNOWN_HOSTS, knownHosts);
			knownHosts = kh == null || kh.isEmpty() ? null : kh;
		}
		setStrictHostKeyChecking(p.getProperty(PROP_STRICT_HOST_KEY_CHECKING, strictHostKeyChecking));
		connectTimeout = us.bringardner.parley.core.util.Durations.toIntMillis(duration(p, PROP_CONNECT_TIMEOUT, connectTimeout));
		serverAliveInterval = us.bringardner.parley.core.util.Durations.toIntMillis(duration(p, PROP_SERVER_ALIVE_INTERVAL, serverAliveInterval));
		setImplementation(p.getProperty(PROP_IMPLEMENTATION, implementation));
		String ttl = p.getProperty(PROP_ATTRIBUTE_CACHE_TTL);
		if( ttl != null && !ttl.trim().isEmpty()) {
			setAttributeCacheTtl(parseTtl(ttl));
		}
		String max = p.getProperty(PROP_MAX_CHANNELS);
		if( max != null && !max.trim().isEmpty()) {
			setMaxChannels(Integer.parseInt(max.trim()));
		}
		String wait = p.getProperty(PROP_CHANNEL_WAIT_TIMEOUT);
		if( wait != null && !wait.trim().isEmpty()) {
			setChannelWaitTimeout(us.bringardner.parley.core.util.Durations.parse(wait));
		}
		String safe = p.getProperty(PROP_SAFE_OVERWRITE);
		if( safe != null && !safe.trim().isEmpty()) {
			setSafeOverwrite(Boolean.parseBoolean(safe.trim()));
		}
		if( p.getProperty(PROP_ELEVATE_PASSWORD) != null ) {
			setElevatePassword(p.getProperty(PROP_ELEVATE_PASSWORD));
		}
		if( p.getProperty(PROP_ELEVATE) != null ) {
			setElevate(p.getProperty(PROP_ELEVATE));
		}
		String buffer = p.getProperty(PROP_BUFFER_SIZE);
		if( buffer != null && !buffer.trim().isEmpty()) {
			// No dialog shows this, so a bad value can't be fixed there and must not stop
			// the connection: say so and keep the size as it is.
			try {
				setBufferSize(clampBufferSize(Long.parseLong(buffer.trim())));
			} catch (NumberFormatException e) {
				logError("Ignoring "+PROP_BUFFER_SIZE+" '"+buffer+"': not a number");
			}
		}
	}

	@Override
	public String getTitle() {
		return FACTORY_ID+"://"+getUser()+"@"+getHost()+":"+getPort();
	}

	/** Works while disconnected, and doesn't include the password. */
	@Override
	public String getURL() {
		return FACTORY_ID+"://"+getUser()+"@"+getHost()+":"+getPort();
	}

	/**
	 * Lists a directory, remembering the owner and group names it shows, and
	 * each entry's attributes for canonical paths (see pathLstat).
	 */
	public List<SftpEntry> ls(String path) throws IOException {
		List<SftpEntry> ret = sftpReadOnly(c -> c.list(path));
		String dir = path.endsWith("/") ? path : path+"/";
		for (SftpEntry e : ret) {
			rememberNames(e);
			String name = e.getFilename();
			if( dir.startsWith("/") && e.getAttrs() != null && !name.equals(".") && !name.equals("..") ) {
				rememberPath(dir+name, e.getAttrs(), null);
			}
		}
		return ret;
	}

	/** Attributes of the path itself, not following a link. */
	public SftpAttributes lstat(String path) throws IOException {
		return sftpReadOnly(c -> c.lstat(path));
	}

	/** Like lstat, but follows symbolic links. */
	public SftpAttributes stat(String path) throws IOException {
		return sftpReadOnly(c -> c.stat(path));
	}

	/**
	 * Remembers the owner and group names from an entry's ls-style long name
	 * ("-rw-r--r--  1 alice staff  12 Sep 28 12:00 name").
	 */
	void rememberNames(SftpEntry e) {
		String longName = e.getLongname();
		SftpAttributes a = e.getAttrs();
		if( longName == null || a == null ) {
			return;
		}
		String[] parts = WHITE_SPACE.split(longName.trim());
		if( parts.length >= 4 ) {
			// put, not putIfAbsent: a listing's name replaces a number remembered by rememberUnknownNames
			userNames.put(a.getUId(), parts[2]);
			groupNames.put(a.getGId(), parts[3]);
		}
	}

	private static final Pattern WHITE_SPACE = Pattern.compile("\\s+");

	/**
	 * Remembers that no listing could name this uid and gid (the directory
	 * can't be listed, or the server sends no long names), so the numbers
	 * stand in for the names. Without this every file with that owner listed
	 * its whole directory again. A later listing that shows the names
	 * replaces them.
	 */
	void rememberUnknownNames(long uid, long gid) {
		userNames.putIfAbsent(uid, ""+uid);
		groupNames.putIfAbsent(gid, ""+gid);
	}

	/** User name for a uid, if a listing has shown it; otherwise null. */
	/**
	 * The number the server gives a user or group name: the name itself if it is a number, else its line of the
	 * server's passwd or group file.
	 *
	 * @param file "/etc/passwd" or "/etc/group"
	 * @param what "user" or "group", for the message
	 * @throws IOException if the server has no such name
	 */
	int idOf(String file, String name, String what) throws IOException {
		if( name != null && name.matches("[0-9]+")) {
			return idAsInt(Long.parseLong(name));
		}
		FileSource list = createFileSource(file);
		if( name != null && list.exists()) {
			try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(list.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
				String line;
				while( (line = in.readLine()) != null ) {
					String[] cols = line.split(":", -1);
					if( cols.length > 2 && cols[0].equals(name) && cols[2].matches("[0-9]+")) {
						return idAsInt(Long.parseLong(cols[2]));
					}
				}
			}
		}
		throw new IOException("invalid "+what+": '"+name+"'");
	}

	/**
	 * A user or group id as parley-files' FileSourceUser keeps it (an int): the same 32 bits
	 * SFTP sends, so ids above 2147483647 read as negative there.
	 */
	static int idAsInt(long id) {
		return (int) id;
	}

	String userName(long uid) {
		return userNames.get(uid);
	}

	/** Group name for a gid, if a listing has shown it; otherwise null. */
	String groupName(long gid) {
		return groupNames.get(gid);
	}

	public String readlink(String path) throws IOException {
		return sftpReadOnly(c -> c.readLink(path));
	}

	/*
	 * Answers kept for working out canonical paths. getCanonicalPath() checks
	 * every element of a path on the server (lstat, and readlink for a link),
	 * so canonical paths of the files in one folder asked the same questions
	 * about the same parent folders again and again: a request per element of
	 * the path, per file. The answers are kept for the attribute cache time
	 * (getAttributeCacheTtl) and dropped, like the files' own cached
	 * attributes, by any change made through this factory (getChangeCount).
	 * A listing fills them in for every entry it lists.
	 */

	/** An lstat answer (null attrs: not there), and the link's target once read. */
	private static final class PathInfo {
		final SftpAttributes attrs;
		final String linkTarget;
		final long at;
		final long change;

		PathInfo(SftpAttributes attrs, String linkTarget, long change) {
			this.attrs = attrs;
			this.linkTarget = linkTarget;
			this.at = System.nanoTime();
			this.change = change;
		}
	}

	/** Most paths kept; past this the whole cache is dropped (it fills again as it's used). */
	static final int MAX_PATHS = 10_000;
	private final Map<String,PathInfo> paths = new ConcurrentHashMap<>();

	private PathInfo freshPath(String path) {
		long ttl = attributeCacheTtl;
		if( ttl == 0 ) {
			return null;
		}
		PathInfo i = paths.get(path);
		if( i == null ) {
			return null;
		}
		if( i.change != getChangeCount() || (ttl > 0 && System.nanoTime() - i.at > ttl * 1_000_000L) ) {
			paths.remove(path, i);
			return null;
		}
		return i;
	}

	private void rememberPath(String path, SftpAttributes attrs, String linkTarget) {
		if( attributeCacheTtl == 0 ) {
			return;
		}
		if( paths.size() >= MAX_PATHS ) {
			paths.clear();
		}
		paths.put(path, new PathInfo(attrs, linkTarget, getChangeCount()));
	}

	/** Forgets the answers kept for canonical paths (refresh()). */
	void forgetPaths() {
		paths.clear();
	}

	/**
	 * lstat for working out a canonical path: a kept answer if there is a
	 * fresh one. Throws NoSuchFileException if the path isn't there.
	 */
	SftpAttributes pathLstat(String path) throws IOException {
		PathInfo i = freshPath(path);
		if( i == null ) {
			SftpAttributes a;
			try {
				a = lstat(path);
			} catch (IOException e) {
				if( SftpFileSource.isNoSuchFile(e) ) {
					rememberPath(path, null, null);
				}
				throw e;
			}
			rememberPath(path, a, null);
			return a;
		}
		if( i.attrs == null ) {
			throw new NoSuchFileException(path);
		}
		return i.attrs;
	}

	/** readlink for working out a canonical path: a kept answer if there is a fresh one. */
	String pathReadlink(String path) throws IOException {
		PathInfo i = freshPath(path);
		if( i != null && i.linkTarget != null ) {
			return i.linkTarget;
		}
		String target = readlink(path);
		if( i != null && i.attrs != null ) {
			rememberPath(path, i.attrs, target);
		}
		return target;
	}

	@Override
	public FileSource getCurrentDirectory() throws  IOException {
		if( currentDir == null ) {
			currentDir = new SftpFileSource(this, sftpReadOnly(c -> c.home()));
		}
		return currentDir;
	}

	@Override
	public void setCurrentDirectory(FileSource dir) {
		currentDir = dir;

	}

	@Override
	public char getPathSeparatorChar() {
		return ':';
	}

	@Override
	public char getSeparatorChar() {
		return '/';
	}

	public void setChunkSize(int chunk_size) {
		this.chunkSize = chunk_size;
		this.chunkSizeExplicit = true;
	}

	public int getChunkSize() {
		return chunkSize;
	}

	/**
	 * The size of one read or write against this server: the chunk size, which random access
	 * and seekable streams use, and what a copy loop should read and write at a time.
	 * Each factory has its own, set from {@link #PROP_BUFFER_SIZE} or here, or else the
	 * JVM default ({@link #defaultBufferSize()}). It isn't part of the connection's session
	 * key, and a stream reads it when it is opened.
	 */
	public int getBufferSize() {
		return chunkSize;
	}

	/**
	 * @param size bytes; kept within {@link #MIN_BUFFER_SIZE} and {@link #MAX_BUFFER_SIZE}
	 * (setChunkSize doesn't limit it)
	 */
	public void setBufferSize(int size) {
		setChunkSize(clampBufferSize(size));
	}


	volatile FileSourceUser remotePrinciple;

	/**
	 * The remote user, with uid and groups, from running "id" on the server.
	 * Accounts without shell access (internal-sftp, chroot) can't run it; then
	 * the uid and primary group come from the owner of the login directory,
	 * which is the account itself on a normal setup. Its other groups are
	 * unknown in that case.
	 */
	@Override
	public FileSourceUser whoAmI() {
		if( remotePrinciple !=null ) {
			return remotePrinciple;
		}

		SharedSession session;
		try {
			connect();
			synchronized (this) {
				session = link.session;
			}
		} catch (IOException e) {
			logDebug("whoAmI: can't connect: "+e);
			return super.whoAmI();
		}
		// Every factory on this connection is the same account, so the answer
		// is kept on the connection; each factory used to run "id" again.
		FileSourceUser known = session == null ? null : session.remoteUser;
		if( known != null ) {
			remotePrinciple = known;
			return known;
		}

		FileSourceUser p = null;
		try {
			String id = runCommand("id");
			p = id == null ? null : FileSourceUser.fromId(id);
		} catch (IOException e) {
			logDebug("whoAmI: 'id' failed, using the login directory's owner: "+e.getMessage());
		}

		if( p == null ) {
			try {
				SftpAttributes home = sftpReadOnly(c -> c.stat(c.home()));
				String groupName = groupName(home.getGId());
				p = new FileSourceUser(idAsInt(home.getUId()), getUser(),
						idAsInt(home.getGId()), groupName == null ? ""+home.getGId() : groupName);
			} catch (IOException e) {
				logDebug("whoAmI: can't read the login directory: "+e);
				return super.whoAmI();
			}
		}

		remotePrinciple = p;
		if( session != null ) {
			session.remoteUser = p;
		}
		return p;
	}

	/** How long runCommand waits for a command to finish. */
	private static final long COMMAND_TIMEOUT_MS = 30_000;

	/**
	 * Runs a command over SSH and returns its output (stdout followed by
	 * stderr). Throws if it exits non-zero or doesn't finish within 30 s.
	 * Needs shell access on the server.
	 */
	public String runCommand(String command) throws IOException {
		return runCommand(command, COMMAND_TIMEOUT_MS);
	}

	/** Like runCommand(command), waiting at most 'timeoutMs' for it to finish. */
	public String runCommand(String command, long timeoutMs) throws IOException {
		SharedSession s = session();
		// the server counts command channels against the same limit as SFTP ones
		Runnable slot = s.pool.reserveSlot();
		SshConnection.ExecResult r;
		try {
			r = s.connection.exec(command, timeoutMs);
		} finally {
			slot.run();
		}
		String output = r.getStdout() + r.getStderr();
		if( r.getExitStatus() != 0) {
			throw new IOException("status="+r.getExitStatus()+" ("+output+")");
		}
		return output;
	}

	@Override
	public FileSource createSymbolicLink(FileSource newFileLink, FileSource existingFile) throws IOException {
		sftp(c -> { c.symlink(existingFile.getAbsolutePath(), newFileLink.getAbsolutePath()); return null; });
		existingFile.refresh();
		newFileLink.refresh();
		return newFileLink;
	}

	/**
	 * A symbolic link that holds the text as given, relative or absolute, to something that need not exist: the
	 * text goes to the server unchanged (SSH_FXP_SYMLINK), where the two-file form sends the target's absolute path.
	 */
	@Override
	public FileSource createSymbolicLink(FileSource newFileLink, String linkText) throws IOException {
		if( linkText == null || linkText.isEmpty() ) {
			throw new IOException("A symbolic link needs text");
		}
		sftp(c -> { c.symlink(linkText, newFileLink.getAbsolutePath()); return null; });
		newFileLink.refresh();
		return newFileLink;
	}

	@Override
	public FileSource createLink(FileSource newFileLink, FileSource existingFile) throws IOException {
		sftp(c -> { c.hardlink(existingFile.getAbsolutePath(), newFileLink.getAbsolutePath()); return null; });
		existingFile.refresh();
		newFileLink.refresh();
		return newFileLink;
	}



}
