package us.bringardner.parley.files.sftp.spi;

import java.io.Closeable;
import java.io.IOException;

/**
 * One authenticated SSH connection. It is safe to use from several threads:
 * each {@link SftpChannel} it opens is independent, and each thread should
 * use its own channel.
 */
public interface SshConnection extends Closeable {

	/** True while the connection is up. */
	boolean isConnected();

	/** Opens a new SFTP channel on this connection. Close it when done. */
	SftpChannel openSftp() throws IOException;

	/**
	 * Whether {@link #openSftp(String)} works with this library.
	 *
	 * @return false unless the library can run SFTP through a command
	 */
	default boolean canRunSftpCommand() {
		return false;
	}

	/**
	 * Opens a new SFTP channel on this connection by running a command on the server instead of
	 * starting the server's sftp subsystem: the command is a program that speaks SFTP on its
	 * standard input and output, such as sudo -n /usr/lib/openssh/sftp-server, so the files are
	 * reached with that program's rights. Close the channel when done.
	 *
	 * @param command what the server runs; it must speak SFTP on standard input and output
	 * @throws IOException if the library can't do this (see {@link #canRunSftpCommand()}) or the command can't start
	 */
	default SftpChannel openSftp(String command) throws IOException {
		throw new IOException("This SSH library can't start SFTP with a command; use the parley library");
	}

	/**
	 * As {@link #openSftp(String)}, after sending input to the command's standard input: the line a
	 * program such as sudo -S reads (the password and a newline) before it starts the SFTP program.
	 *
	 * @param input sent first; the caller clears it afterwards
	 */
	default SftpChannel openSftp(String command, byte[] input) throws IOException {
		throw new IOException("This SSH library can't start SFTP with a command; use the parley library");
	}

	/**
	 * Runs a command on the server (needs shell access) and waits for it.
	 *
	 * @param timeoutMs how long to wait for the command to finish
	 * @throws IOException if it can't run or doesn't finish in time
	 */
	ExecResult exec(String command, long timeoutMs) throws IOException;

	/**
	 * As {@link #exec(String, long)}, with input sent to the command's standard input, then end of input.
	 *
	 * @param stdin what the command reads; the caller clears it afterwards
	 */
	default ExecResult exec(String command, byte[] stdin, long timeoutMs) throws IOException {
		throw new IOException("This SSH library can't send input to a command; use the parley library");
	}

	/** Disconnects. Channels opened on it stop working. */
	@Override
	void close();

	/** Result of {@link SshConnection#exec}. */
	final class ExecResult {
		private final int exitStatus;
		private final String stdout;
		private final String stderr;

		public ExecResult(int exitStatus, String stdout, String stderr) {
			this.exitStatus = exitStatus;
			this.stdout = stdout;
			this.stderr = stderr;
		}

		/** @return the command's exit status */
		public int getExitStatus() {
			return exitStatus;
		}

		/** @return what the command wrote to standard output */
		public String getStdout() {
			return stdout;
		}

		/** @return what the command wrote to standard error */
		public String getStderr() {
			return stderr;
		}
	}
}
