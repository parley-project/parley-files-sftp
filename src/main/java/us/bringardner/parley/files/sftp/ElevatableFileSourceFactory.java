package us.bringardner.parley.files.sftp;

import java.io.IOException;

import us.bringardner.parley.files.FileSourceFactory;

/**
 * A file system whose files can also be reached with the rights of another user (the shell's sudo):
 * the connection allows it, and {@link #elevated()} is the same file system as that user. SFTP does it
 * by starting the server's SFTP program through sudo ({@link SftpFileSourceFactory#PROP_ELEVATE}).
 */
public interface ElevatableFileSourceFactory {

	/** @return true if the connection's settings allow {@link #elevated()} */
	boolean isElevationAllowed();

	/**
	 * The same file system reached with the other user's rights: the same paths, and a connection
	 * of its own that the factory keeps and closes with itself.
	 *
	 * @throws IOException if it is not allowed or can't be started (sudo asks for a password, ...)
	 */
	FileSourceFactory elevated() throws IOException;
}
