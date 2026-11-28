package us.bringardner.parley.files.sftp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.Test;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.sftp.spi.SftpChannel;
import us.bringardner.parley.files.sftp.spi.SshConnection;
import us.bringardner.parley.files.sftp.spi.SshProvider;
import us.bringardner.parley.files.sftp.spi.SshProviders;
import us.bringardner.parley.files.sftp.spi.SshSettings;

/**
 * The elevate setting and SftpFileSourceFactory.elevated(): the second factory runs the command on
 * the first one's SSH connection and has channels of its own. The server here is the ordinary test
 * server, reached through a provider that records the command and answers it with an ordinary channel
 * (what the command would start is the server's business: sudo and sftp-server).
 */
public class SftpElevateTest {

	/** wraps the provider under test: the commands it was asked to run, and whether it says it can */
	static final class Recording implements SshProvider {
		static final String NAME = "elevate-test";
		final SshProvider real;
		final boolean canRun;
		final List<String> commands = new ArrayList<>();
		int channelsOpenedByCommand;

		Recording(SshProvider real, boolean canRun) {
			this.real = real;
			this.canRun = canRun;
		}

		@Override
		public String getName() {
			return NAME;
		}

		@Override
		public SshConnection connect(SshSettings settings) throws IOException {
			SshConnection c = real.connect(settings);
			return new SshConnection() {
				@Override
				public boolean isConnected() {
					return c.isConnected();
				}

				@Override
				public SftpChannel openSftp() throws IOException {
					return c.openSftp();
				}

				@Override
				public boolean canRunSftpCommand() {
					return canRun;
				}

				@Override
				public SftpChannel openSftp(String command) throws IOException {
					synchronized (commands) {
						commands.add(command);
						channelsOpenedByCommand++;
					}
					return c.openSftp();
				}

				@Override
				public ExecResult exec(String command, long timeoutMs) throws IOException {
					return c.exec(command, timeoutMs);
				}

				@Override
				public void close() {
					c.close();
				}
			};
		}
	}

	private static SftpFileSourceFactory connect(Recording r) throws IOException {
		SshProviders.register(r);
		SftpFileSourceFactory f = TestServer.connectSeparately(Recording.NAME);
		return f;
	}

	@Test
	void theSettingIsOffUntilSet() {
		SftpFileSourceFactory f = new SftpFileSourceFactory();
		assertFalse(f.isElevationAllowed());
		assertNull(f.getElevate());
		assertEquals("", f.getConnectProperties().getProperty(SftpFileSourceFactory.PROP_ELEVATE));
		for(String off : new String[] {null, "", "  ", "false", "No", "OFF"}) {
			f.setElevate("true");
			f.setElevate(off);
			assertFalse(f.isElevationAllowed(), "off: "+off);
		}
	}

	@Test
	void trueIsTheDefaultCommandAndOtherTextIsTheCommand() {
		SftpFileSourceFactory f = new SftpFileSourceFactory();
		for(String on : new String[] {"true", "Yes", "ON"}) {
			f.setElevate(on);
			assertEquals(SftpFileSourceFactory.DEFAULT_ELEVATE_COMMAND, f.getElevate(), on);
			assertEquals("true", f.getConnectProperties().getProperty(SftpFileSourceFactory.PROP_ELEVATE));
		}
		f.setElevate("  doas /usr/lib/ssh/sftp-server ");
		assertEquals("doas /usr/lib/ssh/sftp-server", f.getElevate());
		assertEquals("doas /usr/lib/ssh/sftp-server", f.getConnectProperties().getProperty(SftpFileSourceFactory.PROP_ELEVATE));
		SftpFileSourceFactory copy = (SftpFileSourceFactory) f.createThreadSafeCopy();
		assertEquals("doas /usr/lib/ssh/sftp-server", copy.getElevate());
		Properties p = new Properties();
		p.setProperty(SftpFileSourceFactory.PROP_ELEVATE, "true");
		SftpFileSourceFactory g = new SftpFileSourceFactory();
		g.setConnectionProperties(p);
		assertTrue(g.isElevationAllowed());
		assertTrue(SftpFileSourceFactory.DEFAULT_ELEVATE_COMMAND.contains("sudo -n"), "never asks for a password");
	}

	@Test
	void notAllowedSaysWhichSettingToSet() throws Exception {
		Recording r = new Recording(SshProviders.get(TestServer.provider()), true);
		SftpFileSourceFactory f = connect(r);
		try {
			IOException e = assertThrows(IOException.class, f::elevated);
			assertTrue(e.getMessage().contains(SftpFileSourceFactory.PROP_ELEVATE), e.getMessage());
			assertTrue(r.commands.isEmpty());
		} finally {
			f.disConnect();
			SshProviders.unregister(Recording.NAME);
		}
	}

	@Test
	void aLibraryThatCannotRunACommandSaysSo() throws Exception {
		Recording r = new Recording(SshProviders.get(TestServer.provider()), false);
		SftpFileSourceFactory f = connect(r);
		try {
			f.setElevate("true");
			IOException e = assertThrows(IOException.class, f::elevated);
			assertTrue(e.getMessage().contains("can't"), e.getMessage());
			assertTrue(r.commands.isEmpty());
		} finally {
			f.disConnect();
			SshProviders.unregister(Recording.NAME);
		}
	}

	@Test
	void theElevatedFactoryRunsTheCommandOnTheSameConnection() throws Exception {
		Recording r = new Recording(SshProviders.get(TestServer.provider()), true);
		SftpFileSourceFactory f = connect(r);
		FileSource made = null;
		try {
			f.setElevate("true");
			SftpFileSourceFactory e = f.elevated();
			assertNotSame(f, e);
			assertSame(e, f.elevated(), "made once and kept");
			assertFalse(e.isElevationAllowed(), "no sudo of sudo");
			// the same server: what one writes the other reads
			made = f.createFileSource("elevate-test-"+System.nanoTime()+".txt");
			try (OutputStream out = made.getOutputStream()) {
				out.write("hello".getBytes("UTF-8"));
			}
			FileSource same = e.createFileSource(made.getAbsolutePath());
			assertTrue(same.exists());
			assertEquals(5, same.length());
			assertEquals(SftpFileSourceFactory.DEFAULT_ELEVATE_COMMAND, r.commands.get(0));
			assertTrue(r.channelsOpenedByCommand >= 1);
			assertNotSame(f.channelPool(), e.channelPool(), "channels of its own");
			// a copy of the elevated factory is still elevated
			SftpFileSourceFactory copy = (SftpFileSourceFactory) e.createThreadSafeCopy();
			int before = r.channelsOpenedByCommand;
			assertTrue(copy.connect());
			assertTrue(copy.createFileSource(made.getAbsolutePath()).exists());
			assertTrue(r.channelsOpenedByCommand > before, "the copy runs the command too");
			copy.disConnect();
			assertTrue(e.isConnected());
			// closing the person's factory closes the elevated one's channels, and a new connect starts again
			f.disConnect();
			assertFalse(e.isConnected());
		} finally {
			try {
				if( made != null && f.connect()) {
					f.createFileSource(made.getAbsolutePath()).delete();
				}
			} finally {
				f.disConnect();
				SshProviders.unregister(Recording.NAME);
			}
		}
	}

	@Test
	void elevatedAgainAfterTheConnectionWasMadeAgain() throws Exception {
		Recording r = new Recording(SshProviders.get(TestServer.provider()), true);
		SftpFileSourceFactory f = connect(r);
		try {
			f.setElevate("echo hi");
			SftpFileSourceFactory first = f.elevated();
			f.disConnect();
			assertFalse(first.isConnected());
			assertTrue(f.connect());
			SftpFileSourceFactory second = f.elevated();
			assertNotSame(first, second);
			assertTrue(second.isConnected());
			assertEquals("echo hi", r.commands.get(r.commands.size()-1));
		} finally {
			f.disConnect();
			SshProviders.unregister(Recording.NAME);
		}
	}
}
