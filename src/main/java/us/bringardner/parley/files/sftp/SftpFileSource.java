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
 * ~version~V000.01.06-V000.01.05-V000.00.02-V000.01.01-V000.01.00-V000.00.01-V000.00.00-
 */
package us.bringardner.parley.files.sftp;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.List;


import us.bringardner.parley.core.BaseObject;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.FileSourceFilter;
import us.bringardner.parley.files.FileSourceProgress;
import us.bringardner.parley.files.FileSourceGroup;
import us.bringardner.parley.files.FileSourceRandomAccessStream;
import us.bringardner.parley.files.IRandomAccessStream;
import us.bringardner.parley.files.FileSourceUser;
import us.bringardner.parley.files.ISeekableInputStream;
import us.bringardner.parley.files.StreamOption;
import us.bringardner.parley.files.StreamOptions;
import us.bringardner.parley.files.fileproxy.FileProxy;
import us.bringardner.parley.files.sftp.spi.SftpAttributes;
import us.bringardner.parley.files.sftp.spi.SftpChannel;
import us.bringardner.parley.files.sftp.spi.SftpEntry;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;

public class SftpFileSource extends BaseObject implements FileSource {


	private static final long serialVersionUID = 1L;


	private class SftpOutputStream extends OutputStream implements us.bringardner.parley.files.Syncable {

		/** Each stream has its own SFTP channel, so streams can be used from any thread. */
		private final SftpChannel mySftp;
		private final OutputStream out;
		/**
		 * With the factory's safeOverwrite: the temporary file the data goes to,
		 * and the file close() puts it in place of. Otherwise both are null.
		 */
		private final String tempPath;
		private final String targetPath;
		/** The provider's stream, under any buffer: it may be Syncable. */
		private final OutputStream opened;

		SftpOutputStream (boolean append) throws IOException {
			this(append, 0);
		}

		/** @param bufferSize a buffer of this size in front of the library's stream, or 0 for none */
		SftpOutputStream (boolean append, int bufferSize) throws IOException {
			// opening for write can create or empty the file: every handle forgets what it knew
			factory.noteChange();
			attr = null;
			exists = null;

			mySftp = factory.openSftp();
			String temp = null;
			String target = null;
			OutputStream o;
			try {
				if( !append && factory.isSafeOverwrite()) {
					target = replaceTarget();
					temp = tempPathFor(target);
					o = mySftp.write(temp, false);
				} else {
					o = mySftp.write(path, append);
				}
			} catch (IOException | RuntimeException e) {
				// don't leak the channel when the open fails
				mySftp.close();
				throw e;
			}
			this.opened = o;
			this.out = bufferSize > 0 ? new BufferedOutputStream(o, bufferSize) : o;
			tempPath = temp;
			targetPath = target;
		}

		/** The file to replace: this one, or the one a symbolic link here points to. */
		private String replaceTarget() throws IOException {
			try {
				if( mySftp.lstat(path).isLink()) {
					return getCanonicalPath();   // replace what it points to, and keep the link
				}
			} catch (NoSuchFileException e) {
				// a new file
			}
			return path;
		}

		/** Puts the temporary file in place of the target, keeping the target's permission bits. */
		private void putInPlace() throws IOException {
			int mode = -1;
			try {
				mode = mySftp.stat(targetPath).getPermissions() & 07777;
			} catch (NoSuchFileException e) {
				// no old file: the new one keeps the server's default permissions
			}
			if( mode >= 0 ) {
				mySftp.chmod(tempPath, mode);
			}
			mySftp.replace(tempPath, targetPath);
		}
		@Override
		public void write(int b) throws IOException {
			out.write(b);
		}

		private boolean closed = false;

		/**
		 * Closing sends the last buffered data and checks the server's replies,
		 * so an error here (disk full, quota, permission) means the file is
		 * incomplete. It used to be swallowed; now it's thrown.
		 */
		@Override
		public void close() throws IOException {
			if( closed ) {
				return;
			}
			closed = true;
			try {
				out.close();
				if( tempPath != null ) {
					putInPlace();
				}
			} catch (IOException | RuntimeException e) {
				if( tempPath != null ) {
					// the old file is untouched; don't leave the half-written copy
					try {
						factory.sftp(c -> { c.remove(tempPath); return null; });
					} catch (NoSuchFileException e2) {
						// already gone
					} catch (IOException | RuntimeException e2) {
						e.addSuppressed(e2);
					}
				}
				throw e;
			} finally {
				mySftp.close();
				clearAttr();
			}
		}

		@Override
		public void flush() throws IOException {
			out.flush();
		}

		/**
		 * Sends what is held, then asks the server to put the file on its storage where the provider
		 * and the server can ({@code fsync@openssh.com}). While a safe overwrite is under way that is
		 * the temporary file, which takes the target's name when the stream is closed.
		 */
		@Override
		public void sync() throws IOException {
			out.flush();
			if( opened instanceof us.bringardner.parley.files.Syncable ) {
				((us.bringardner.parley.files.Syncable) opened).sync();
			}
		}

		@Override
		public void write(byte[] b, int off, int len) throws IOException {
			out.write(b, off, len);
			//attr = null;
		}

		@Override
		public void write(byte[] b) throws IOException {
			out.write(b);
			//attr = null;
		}


	}

	private class SftpInputStream extends InputStream {

		/** Each stream has its own SFTP channel, so streams can be used from any thread. */
		private final SftpChannel mySftp;
		private final InputStream in;

		SftpInputStream() throws IOException {
			this(0);
		}

		public SftpInputStream(long skipTo) throws IOException {
			this(skipTo, 0);
		}

		/** @param bufferSize a buffer of this size in front of the library's stream, or 0 for none */
		public SftpInputStream(long skipTo, int bufferSize) throws IOException {
			// Reading changes nothing worth asking the server about again, so the
			// cached attributes are kept (clearing them cost a stat after every read).
			if( isDirectory() ) {
				// a FileInputStream refuses a directory; the server may let us open one
				throw new FileNotFoundException(path + " (Is a directory)");
			}
			mySftp = factory.openSftp();
			try {
				InputStream opened = mySftp.read(path, skipTo);
				in = bufferSize > 0 ? new BufferedInputStream(opened, bufferSize) : opened;
			} catch (IOException | RuntimeException e) {
				// don't leak the channel when the open fails
				mySftp.close();
				throw e;
			}

		}

		@Override
		public int read() throws IOException {
			return in.read();
		}

		@Override
		public int available() throws IOException {
			return in.available();
		}

		@Override
		public void close() throws IOException {
			try {
				in.close();
			} finally {
				mySftp.close();
			}
		}

		@Override
		public synchronized void mark(int arg0) {

			in.mark(arg0);
		}

		@Override
		public boolean markSupported() {

			return in.markSupported();
		}

		@Override
		public int read(byte[] arg0, int arg1, int arg2) throws IOException {

			return in.read(arg0, arg1, arg2);
		}

		@Override
		public int read(byte[] arg0) throws IOException {

			return in.read(arg0);
		}

		@Override
		public synchronized void reset() throws IOException {

			in.reset();
		}

		@Override
		public long skip(long arg0) throws IOException {

			return in.skip(arg0);
		}

	}

	private String name;
	/*
	 * Cached answers from the server. They are trusted for the factory's
	 * attribute cache time (getAttributeCacheTtl); after that the next call
	 * asks the server again. Directory listings are not cached at all.
	 */
	private SftpAttributes attr;
	private Boolean exists;
	/** System.nanoTime() when the cached answers above and below were filled. */
	private long cachedAt;
	/** The factory's change count when they were filled: a change made since drops them. */
	private long seenChange;
	private String path;
	private SftpFileSourceFactory factory;
	private Boolean isLink;
	/** lstat of a symbolic link: the link's own owner and times (D78); only kept for a link */
	private SftpAttributes linkAttr;


	private SftpFileSource parent;
	private FileSource linkedTo;
	private FileSourceUser owner;
	private FileSourceGroup group;

	/**
	 * Construct a new SftpFileSource from 'factory' 
	 * 
	 * @param factory
	 * @param path
	 */
	SftpFileSource(SftpFileSourceFactory factory, String path) {
		this.factory = factory;
		this.path = path;
		if( path.equals("/")) {
			name = "/";
		} else {
			name = path.substring(path.lastIndexOf('/')+1);
		}
	}

	/**
	 * Construct a new SftpFileSource as a child of 'parent'.
	 * 
	 * @param factory
	 * @param parent
	 * @param name: this is the child file name (appended to the parent path)  
	 * @throws IOException
	 */
	private SftpFileSource(SftpFileSourceFactory factory, SftpFileSource parent, String name) throws IOException {
		this.parent = parent;
		this.factory = factory;
		this.name = name;
		// the parent's own path: resolving links here would cost a server round trip per child
		String parentPath = parent.path;
		this.path = parentPath.endsWith("/") ? parentPath+name : parentPath+"/"+name;
	}

	/**
	 * Construct a SftpFileSource as a child of parent .
	 * 
	 * @param factory
	 * @param parent
	 * @param entry : The list entry for this file.
	 */
	private SftpFileSource(SftpFileSourceFactory factory, SftpFileSource parent, SftpEntry entry) {
		this.factory = factory;

		this.parent = parent;
		this.name = entry.getFilename();
		if( parent.path.equals("/")) {
			this.path = "/"+this.name;
		} else {
			this.path = parent.path+"/"+this.name;
		}
		factory.rememberNames(entry);

		SftpAttributes a = entry.getAttrs();
		if( a.isLink()) {
			// A listing describes the link itself. Leave the attributes to be
			// read with stat(), which follows the link like java.io.File does.
			this.isLink = true;
		} else {
			this.attr = a;
			this.isLink = false;
			//  We have a list entry so this file MUST exists.
			this.exists = (true);
		}
		this.cachedAt = System.nanoTime();
		this.seenChange = factory.getChangeCount();
	}

	/**
	 * Lists the directory. Every call asks the server, like java.io.File, so
	 * a listing is never stale; the listing carries every child's attributes,
	 * so isDirectory()/length() on the results cost nothing more. (Listings
	 * used to be cached per object, so a change made through another object,
	 * or by another program, was never seen.)
	 *
	 * @return the children, or null if this is a file or doesn't exist
	 */
	private SftpFileSource[] getKids(FileSourceProgress monitor) throws IOException {
		if( monitor != null) monitor.setProgress(0);
		SftpFileSource[] ret = null;
		if( !knownToBeAFile() ) {
			// List first: a stat before every listing cost a round trip each time.
			// Only a listing that fails asks what's there (below).
			List<SftpFileSource> list = new ArrayList<SftpFileSource>();
			try {
				List<SftpEntry> ls = factory.ls(path);
				if( listsItself(ls) && isFile() ) {
					// some libraries (JSch) list a file as itself: a file has no list, as java.io.File
					ls = null;
					list = null;
				}
				int cnt = 0;
				for (SftpEntry e : ls == null ? List.<SftpEntry>of() : ls) {
					cnt++;
					if( ! (e.getFilename().equals(".") || e.getFilename().equals(".."))) {
						list.add(new SftpFileSource(factory, this,e));
					}
					if( monitor != null) monitor.setProgress((int)((long)cnt*monitor.getMaximum()/ls.size()));
				}
			} catch (IOException | java.io.UncheckedIOException failure) {
				// the MINA library reports a missing directory as an unchecked exception
				IOException e = failure instanceof java.io.UncheckedIOException
						? ((java.io.UncheckedIOException) failure).getCause() : (IOException) failure;
				if( isNoSuchFile(e)) {
					synchronized (this) {
						attr = null;
						exists = null;
						isLink = null;
						owner = null;
						group = null;
						linkedTo = null;
						startClockIfEmpty();
						exists = false;
					}
					// as java.io.File: a path that isn't there has no list (it was an empty one)
					list = null;
				} else if( isFile() ) {
					// as java.io.File: a file has no list (servers fail listing one in different ways)
					list = null;
				} else {
					throw e;
				}
			}
			if( list != null ) {
				lookUpLinks(list);
			}
			ret = list == null ? null : list.toArray(new SftpFileSource[list.size()]);
		}

		if( monitor != null) monitor.setProgress(monitor.getMaximum());
		return ret;
	}

	/**
	 * Whether a listing of this path could be the file itself, not a folder's
	 * entries: one entry, not a folder, with this file's own name. (A folder
	 * that holds only a file of its own name looks the same; isFile() tells.)
	 */
	private boolean listsItself(List<SftpEntry> ls) {
		if( ls.size() != 1 ) {
			return false;
		}
		SftpEntry e = ls.get(0);
		return e.getFilename().equals(name) && (e.getAttrs() == null || !e.getAttrs().isDir());
	}

		/** True if the cached attributes, while fresh, say this is a file; never asks the server. */
	private synchronized boolean knownToBeAFile() {
		expireIfStale();
		return attr != null && !attr.isDir();
	}

	/** How many links' targets are looked up at once; see lookUpLinks. Within the pool's idle channels. */
	static final int LINK_LOOKUPS_AT_ONCE = 4;

	/** Daemon threads for lookUpLinks; idle ones end after a minute. */
	private static final java.util.concurrent.ExecutorService LINK_LOOKUPS =
			new java.util.concurrent.ThreadPoolExecutor(0, Integer.MAX_VALUE, 60, java.util.concurrent.TimeUnit.SECONDS,
					new java.util.concurrent.SynchronousQueue<>(), r -> {
						Thread t = new Thread(r, "SFTP link lookup");
						t.setDaemon(true);
						return t;
					});

	/**
	 * A listing describes a link itself, not what it points to, so each link
	 * in a listing costs a stat (is it a directory? how big?) and a readlink
	 * when it's asked about. Asked one at a time, a folder with many links
	 * (/usr/lib, say) waited for each in turn; this asks for several at once,
	 * each on its own channel, and keeps the answers in the children.
	 * Failures are left for the child to report when it's asked.
	 */
	private void lookUpLinks(List<SftpFileSource> kids) {
		List<SftpFileSource> links = new ArrayList<>();
		for (SftpFileSource k : kids) {
			if( Boolean.TRUE.equals(k.isLink) ) {
				links.add(k);
			}
		}
		if( links.size() < 2 ) {
			return;   // one is asked about as quickly when it's used
		}
		java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
		Runnable worker = () -> {
			for (int i; (i = next.getAndIncrement()) < links.size(); ) {
				SftpFileSource k = links.get(i);
				try {
					k.getAttr();
					k.getLinkedTo();
				} catch (IOException | RuntimeException e) {
					// asked again, and reported, when the file is used
				}
			}
		};
		int threads = Math.min(LINK_LOOKUPS_AT_ONCE, links.size());
		List<java.util.concurrent.Future<?>> running = new ArrayList<>();
		try {
			for (int t = 1; t < threads; t++) {
				running.add(LINK_LOOKUPS.submit(worker));
			}
		} catch (java.util.concurrent.RejectedExecutionException e) {
			// fewer at once
		}
		worker.run();   // this thread does its share
		for (java.util.concurrent.Future<?> f : running) {
			try {
				f.get();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			} catch (java.util.concurrent.ExecutionException e) {
				// the worker catches its own failures
			}
		}
	}

	private synchronized void clearOwner() {
		factory.noteChange();
		attr = null;
		owner = null;
		group = null;
	}

	/** Forget cached attributes, so the next call re-reads them from the server. */
	synchronized void clearAttr()  {
		// something changed (this is called after every change): every handle drops what it knew
		factory.noteChange();
		attr = null;
		exists = null;
		linkAttr = null;
	}

	/**
	 * Drops the cached answers once they are older than the factory's
	 * attribute cache time: 0 means never trust them, a negative time means
	 * keep them until refresh().
	 */
	/**
	 * Call before caching a new answer. Starts the clock if nothing is cached
	 * yet, so cachedAt is always the time of the oldest cached answer and
	 * refilling one value never extends the life of the others.
	 */
	private void startClockIfEmpty() {
		if( attr == null && exists == null && isLink == null && owner == null && group == null ) {
			cachedAt = System.nanoTime();
			seenChange = factory.getChangeCount();
		}
	}

	private synchronized void expireIfStale() {
		long ttl = factory.getAttributeCacheTtl();
		if( ttl < 0 ) {
			return;
		}
		if( ttl == 0 || System.nanoTime() - cachedAt > ttl * 1_000_000L || seenChange != factory.getChangeCount() ) {
			attr = null;
			exists = null;
			isLink = null;
			linkAttr = null;
			linkedTo = null;
			owner = null;
			group = null;
		}
	}

	/**
	 * True when the server says the file doesn't exist. Uses the SFTP status
	 * code, not the message text, which differs between servers
	 * ("No such file", "No such file or directory", "File not found", ...).
	 */
	static boolean isNoSuchFile(IOException e) {
		return e instanceof NoSuchFileException
				|| (e.getMessage() != null && e.getMessage().endsWith("not a valid file path"));
	}

	/**
	 * The file's attributes, following symbolic links like java.io.File does:
	 * a link to a directory is a directory, and a link whose target is missing
	 * doesn't exist. Returns null if the file doesn't exist.
	 */
	private synchronized SftpAttributes getAttr() throws IOException {
		expireIfStale();
		if( attr == null ) {
			SftpAttributes a = null;
			Boolean e1;
			try {
				a = factory.stat(path);
				e1 = true;
			} catch (IOException e) {
				if( isNoSuchFile(e)) {
					e1 = false;
				} else {
					throw e;
				}
			}
			startClockIfEmpty();
			attr = a;
			exists = e1;
		}
		return attr;
	}

	/** Attributes of the path itself, without following a link; null if there's nothing there. */
	private SftpAttributes getLinkAttr() throws IOException {
		try {
			return factory.lstat(path);
		} catch (IOException e) {
			if( isNoSuchFile(e)) {
				return null;
			}
			throw e;
		}
	}

	/**
	 * The attributes that are the path's own owner, group and times: for a symbolic link
	 * the link's (lstat), as java.nio's NOFOLLOW_LINKS reads them (D78), otherwise the
	 * same as {@link #getAttr()}. Whether this user may read, write or run it (hasPermission) is the
	 * target's (getAttr()), as access(2) has it.
	 * Null if there's nothing there.
	 */
	private synchronized SftpAttributes ownAttr() throws IOException {
		expireIfStale();
		if( isLink == null ) {
			SftpAttributes self = getLinkAttr();
			startClockIfEmpty();
			isLink = self != null && self.isLink();
			if( isLink ) {
				linkAttr = self;
			}
		}
		if( isLink ) {
			if( linkAttr == null ) {
				startClockIfEmpty();
				linkAttr = getLinkAttr();
			}
			return linkAttr;
		}
		return getAttr();
	}

	/**
	 * Permission check against the remote user from whoAmI(). Root can read
	 * and write anything, and execute a folder or anything with an execute bit set.
	 */
	private boolean hasPermission(int ownerBit) throws IOException {
		SftpAttributes a = getAttr();
		if( a == null ) {
			return false;
		}
		int perm = a.getPermissions();
		FileSourceUser me = factory.whoAmI();
		if( me.getId() == 0 ) {
			// as on Unix (D79): read and write anything; execute a folder, or a file with any execute bit
			return ownerBit != 0100 || a.isDir() || (perm & 0111) != 0;
		}
		if( me.getId() == a.getUId()) {
			return (perm & ownerBit) != 0;
		}
		if( me.hasGroup(SftpFileSourceFactory.idAsInt(a.getGId()))) {
			return (perm & (ownerBit >> 3)) != 0;
		}
		return (perm & (ownerBit >> 6)) != 0;
	}
	
	/**
	 * Tests whether the application can execute the file denoted by this abstract pathname. 
	 * This is only here for comparability with java.io.File.  
	 * 
	 * @return
	 * @throws IOException 
	 * 
	 */
	@Override
	public boolean canExecute() throws IOException {
		// Connection and server errors are thrown; they used to be swallowed as "false".
		return hasPermission(0100);
	}


	/**
	 * Tests whether the application can read the 
	 * file denoted by this abstract pathname.
	 * This is only here for comparability with java.io.File.  
	 * 
	 * @return true if and only if the file system actually contains a file denoted by this abstract pathname 
	 * 	and the application is allowed to read the file; false otherwise.  
	 * @throws IOException 
	 * 
	 */
	@Override
	public boolean canRead() throws IOException {
		// Connection and server errors are thrown; they used to be swallowed as "false".
		return hasPermission(0400);
	}

	/**
	 * Tests whether the application can modify the file denoted by this abstract pathname. 
	 * This is only here for comparability with java.io.File.  
	 * 
	 * @return
	 * @throws IOException 
	 * 
	 */
	@Override
	public boolean canWrite() throws IOException {
		// Connection and server errors are thrown; they used to be swallowed as "false".
		return hasPermission(0200);
	}

	/**
	 * Orders by absolute path, consistent with equals(). It used to compare
	 * with the other object's toString() and, on an error, print a stack
	 * trace and return -1, which breaks sorting (a < b and b < a).
	 *
	 * @throws NullPointerException if o is null, as Comparable requires
	 */
	@Override
	public int compareTo(Object o) {
		String other = o instanceof FileSource ? ((FileSource) o).getAbsolutePath() : o.toString();
		return path.compareTo(other);
	}

	@Override
	public long getCreateDate() throws IOException {
		return 0;
	}

	@Override
	public String getContentType() {
		return FileProxy.getContentType(getName());
	}

	/**
	 * One character of the "-rwxr-xr-x" permission string, or ' ' if the file
	 * doesn't exist (so every permission check answers false).
	 */
	private char permissionChar(int idx) throws IOException {
		// the mode bits are lstat's: a symbolic link's own (D78); canRead, canWrite and canExecute follow the link
		SftpAttributes a = ownAttr();
		return a == null ? ' ' : a.getPermissionsString().charAt(idx);
	}

	@Override
	public boolean canOwnerRead() throws IOException {
		return permissionChar(1) == 'r';
	}

	@Override
	public boolean canOwnerWrite() throws IOException {
		return permissionChar(2) == 'w';
	}

	@Override
	public boolean canOwnerExecute() throws IOException {
		return permissionChar(3) == 'x';
	}

	@Override
	public boolean canGroupRead() throws IOException {
		return permissionChar(4) == 'r';
	}

	@Override
	public boolean canGroupWrite() throws IOException {
		return permissionChar(5) == 'w';
	}

	@Override
	public boolean canGroupExecute() throws IOException {
		return permissionChar(6) == 'x';
	}

	@Override
	public boolean canOtherRead() throws IOException {
		return permissionChar(7) == 'r';
	}

	@Override
	public boolean canOtherWrite() throws IOException {
		return permissionChar(8) == 'w';
	}

	@Override
	public boolean canOtherExecute() throws IOException {
		return permissionChar(9) == 'x';
	}

	/**
	 * Creates an empty file if, and only if, nothing is at this path, like
	 * java.io.File: true if it was created, false if something was already
	 * there. It used to check the cached exists() and then open with truncate,
	 * so a file created elsewhere since the cache was filled was emptied.
	 */
	@Override
	public synchronized boolean createNewFile() throws IOException {
		boolean created = factory.sftp(c -> c.createNew(path));
		clearAttr();
		return created;
	}

	@Override
	public FileSource getChild(String path) throws IOException {
		path = path.replace('\\', '/');
		if( path.startsWith("/")) {
			path = path.substring(1);
		}
		if( path.endsWith("/")) {
			path = path.substring(0, path.length()-1);
		}
		String parts [] = path.split("[/]");
		SftpFileSource ret = new SftpFileSource(factory,this,parts[0]);
		for(int idx=1; idx < parts.length; idx++ ) {
			ret = new SftpFileSource(factory,ret,parts[idx]);
		}

		return ret;
	}


	@Override
	public synchronized boolean delete() throws IOException {
		boolean ret = false;
		SftpAttributes self = getLinkAttr();   // the path itself, so a link is removed, not its target
		if( self == null ) {
			return false;   // like java.io.File: nothing to delete
		}
		if( self.isDir() ) {
			try {
				factory.sftp(c -> { c.rmdir(path); return null; });
			} catch (IOException e) {
				// as java.io.File: a directory that isn't empty can't be deleted, and that is
				// false, not an exception. Any other failure is still reported.
				if( hasChildren() ) {
					return false;
				}
				throw e;
			}
		} else {
			factory.sftp(c -> { c.remove(path); return null; });
		}
		clearAttr();
		ret = true;
		return ret;
	}

	/** Whether this directory has anything in it (one listing). */
	private boolean hasChildren() {
		try {
			for(SftpEntry e : factory.ls(path)) {
				String name = e.getFilename();
				if( !name.equals(".") && !name.equals("..") ) {
					return true;
				}
			}
		} catch (IOException | RuntimeException e) {
			// can't tell: not known to have children
		}
		return false;
	}

	@Override
	public synchronized  boolean exists() throws IOException {
		expireIfStale();
		if( exists == null ) {
			getAttr();
		}
		return exists.booleanValue();
	}

	@Override
	public FileSourceFactory getFileSourceFactory() {
		return factory;
	}

	@Override
	public String getAbsolutePath() {
		return path;
	}

	/**
	 * The path with "." and ".." resolved and symbolic links followed (BJL-12).
	 * <p>
	 * Each element is checked on the server (lstat, and readlink for a link), because
	 * the SFTP protocol doesn't require REALPATH to follow links. Below the first element
	 * that doesn't exist the rest is resolved by name, until a ".." climbs back into
	 * existing directories. Fails (IOException) rather than guess if an element can't be
	 * checked, e.g. permission denied; isChildOfMine then answers false.
	 */
	@Override
	public String getCanonicalPath() throws IOException {
		String abs = path;
		if( !abs.startsWith("/")) {
			abs = factory.getCurrentDirectory().getAbsolutePath()+"/"+abs;
		}
		return canonicalize(factory, abs);
	}

	/**
	 * A name for a temporary file beside 'target': ".name.random.tmp" in the
	 * same directory, so renaming it over the target stays on one file system.
	 */
	static String tempPathFor(String target) {
		int slash = target.lastIndexOf('/');
		String dir = slash < 0 ? "" : target.substring(0, slash + 1);
		String name = target.substring(slash + 1);
		return dir+"."+name+"."+Long.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextLong() & Long.MAX_VALUE)+".tmp";
	}

	/** As in POSIX (SYMLOOP_MAX / Linux ELOOP). */
	static final int MAX_LINKS = 40;

	/**
	 * The canonical path, as java.io.File's: links and "." and ".." are resolved. A path that
	 * can't be resolved all the way (it leads through a link that points at nothing) is resolved
	 * as far as it goes, and what is left stays as it was written, so a link that leads nowhere
	 * keeps its own name.
	 */
	static String canonicalize(SftpFileSourceFactory factory, String absolutePath) throws IOException {
		int[] links = new int[1];
		String resolved = resolve(factory, absolutePath, links);
		if( links[0] == 0 || exists(factory, resolved) ) {
			return resolved;
		}
		List<String> parts = new ArrayList<>();
		for(String part : absolutePath.split("/")) {
			if( part.isEmpty() || part.equals(".") ) {
				continue;
			}
			if( part.equals("..") ) {
				if( !parts.isEmpty() ) {
					parts.remove(parts.size()-1);
				}
				continue;
			}
			parts.add(part);
		}
		for(int k = parts.size()-1; k >= 0; k--) {
			String head = "/" + String.join("/", parts.subList(0, k));
			String r = resolve(factory, head, new int[1]);
			if( exists(factory, r) ) {
				String rest = String.join("/", parts.subList(k, parts.size()));
				return r.equals("/") ? "/" + rest : r + "/" + rest;
			}
		}
		return "/" + String.join("/", parts);
	}

	private static boolean exists(SftpFileSourceFactory factory, String path) throws IOException {
		if( path.equals("/") ) {
			return true;
		}
		try {
			return factory.pathLstat(path) != null;
		} catch (IOException e) {
			if( isNoSuchFile(e) ) {
				return false;
			}
			throw e;
		}
	}

	private static String resolve(SftpFileSourceFactory factory, String absolutePath, int[] linkCount) throws IOException {
		Deque<String> todo = new ArrayDeque<>(Arrays.asList(absolutePath.split("/")));
		List<String> done = new ArrayList<>();
		// index in 'done' of the first element that doesn't exist, or -1
		int missingAt = -1;
		int links = 0;
		while( !todo.isEmpty()) {
			String part = todo.pollFirst();
			if( part.isEmpty() || part.equals(".")) {
				continue;
			}
			if( part.equals("..")) {
				if( !done.isEmpty()) {
					done.remove(done.size()-1);
				}
				if( missingAt >= done.size()) {
					// back in directories that exist: check links again
					missingAt = -1;
				}
				continue;
			}
			done.add(part);
			if( missingAt >= 0 ) {
				continue;
			}
			String current = "/"+String.join("/", done);
			SftpAttributes a;
			try {
				a = factory.pathLstat(current);
			} catch (IOException e) {
				if( isNoSuchFile(e)) {
					missingAt = done.size()-1;
					continue;
				}
				throw e;
			}
			if( a != null && a.isLink()) {
				if( ++links > MAX_LINKS ) {
					throw new IOException("Too many levels of symbolic links: "+absolutePath);
				}
				String target = factory.pathReadlink(current);
				// a relative target is relative to the link's directory
				done.remove(done.size()-1);
				if( target.startsWith("/")) {
					done.clear();
				}
				List<String> t = Arrays.asList(target.split("/"));
				for(int idx = t.size()-1; idx >= 0; idx--) {
					todo.addFirst(t.get(idx));
				}
			}
		}

		linkCount[0] = links;
		return "/"+String.join("/", done);
	}

	@Override
	public String getName() {
		return name;
	}

	/**
	 * The parent's path, as java.io.File.getParent(): "/" for a file at the
	 * top ("/a"), null for "/" itself. (It used to be null for "/a" too, so
	 * walking up from a path stopped short of the root.)
	 */
	@Override
	public String getParent() {
		String ret = null;
		if( !path.equals("/")) {
			int idx = path.lastIndexOf("/");
			if( idx > 0 ) {
				ret = path.substring(0,idx);
			} else if( idx == 0 ) {
				ret = "/";
			}
		}
		return ret;
	}

	@Override
	public  synchronized FileSource getParentFile() {
		if( parent == null ) {
			String pp = getParent();
			if( pp != null ) {
				parent = new SftpFileSource(factory, pp);
			}
		}

		return parent;
	}

	@Override
	public synchronized  boolean isDirectory() throws IOException {
		SftpAttributes a = getAttr();

		return a == null ? false :  a.isDir();
	}

	@Override
	public synchronized  boolean isFile() throws IOException {
		SftpAttributes a = getAttr();

		return a == null ? false :  !a.isDir();
	}

	@Override
	public synchronized  long length() throws IOException {
		// a symbolic link's own length, the length of its text, as lstat has it (D78); reading follows
		// the link, see contentLength()
		SftpAttributes own = ownAttr();
		if( own != null && own.isLink() ) {
			return own.getSize();
		}
		if( exists()) {
			return getAttr().getSize();
		} else {
			return 0;
		}
	}

	@Override
	public synchronized  long lastModified() throws IOException {
		// a symbolic link has its own time, even one that points at nothing (D78)
		SftpAttributes a = ownAttr();
		return a == null ? 0 : ((long)a.getMTime())*1000l;
	}

	@Override
	public String[] list() throws IOException {
		FileSource[] list = listFiles();
		if( list == null ) {
			return null;   // as java.io.File: not a directory (missing, or a plain file)
		}
		String ret [] = new String[list.length];
		for (int idx = 0; idx < ret.length; idx++) {
			ret[idx] = list[idx].getName();
		}

		return ret;
	}

	@Override
	public String[] list(FileSourceFilter filter) throws IOException {
		FileSource [] list = listFiles(filter);
		if( list == null ) {
			return null;   // as java.io.File: not a directory (missing, or a plain file)
		}
		String ret [] = new String[list.length];
		for (int idx = 0; idx < ret.length; idx++) {
			ret[idx] = list[idx].getName();
		}

		return ret;
	}

	/**
	 * Not synchronized: a listing can take a while (a round trip or more,
	 * and the links' targets), and holding this file's lock for it held up
	 * every other call on the file meanwhile (getParentFile(), say), on
	 * whatever thread made them: the viewer's event thread. getKids()
	 * changes this file's fields only under its lock.
	 */
	@Override
	public FileSource[] listFiles() throws IOException {
		return getKids(null);
	}

	@Override
	public FileSource[] listFiles(FileSourceFilter filter) throws IOException {
		List<FileSource> ret = new ArrayList<FileSource>();
		FileSource[] list = listFiles();
		if( list == null ) {
			return null;   // as java.io.File: not a directory (missing, or a plain file)
		}
		for (FileSource f : list) {
			if( filter == null || filter.accept(f)) {
				ret.add(f);
			}
		}
		return ret.toArray(new FileSource[ret.size()]);
	}

	@Override
	/**
	 * Makes this one directory. As java.io.File.mkdir, false if something is
	 * already there or the parent is missing (it used to throw an IOException
	 * then); other failures, a refused permission or a lost connection, still
	 * throw.
	 */
	public synchronized  boolean mkdir() throws IOException {
		try {
			factory.sftp(c -> { c.mkdir(path); return null; });
		} catch (IOException e) {
			clearAttr();
			if( exists()) {
				return false;
			}
			FileSource p = getParentFile();
			if( p instanceof SftpFileSource ) {
				((SftpFileSource) p).clearAttr();
			}
			if( p != null && !p.isDirectory()) {
				return false;
			}
			throw e;
		}
		clearAttr();   // forgets this handle's answers, and tells the others something changed
		return exists();
	}

	/**
	 * As java.io.File.mkdirs: makes this directory and any missing parents, and is true only if
	 * it made it. False when there is already a directory, or a file, at the path (it used to be
	 * true for a directory that was already there). If another program makes one of the
	 * directories meanwhile, that's success: mkdir used to fail on it with an IOException, which
	 * a cached exists() made likely for up to the cache time.
	 */
	@Override
	public  synchronized boolean mkdirs() throws IOException {
		if( exists()) {
			return false;
		}
		return ensureDirectory();
	}

	/** True if there is a directory at this path afterwards: it was there, or it and its parents were made. */
	private synchronized boolean ensureDirectory() throws IOException {
		if( exists()) {
			return isDirectory();
		}
		FileSource p = getParentFile();
		if( p instanceof SftpFileSource ) {
			if( !((SftpFileSource) p).ensureDirectory() ) {
				return false;
			}
		} else if( p != null && !p.mkdirs() ) {
			return false;
		}
		if( mkdir()) {
			return true;
		}
		clearAttr();
		return isDirectory();   // made by someone else since exists() was answered
	}

	@Override
	public synchronized  boolean renameTo(FileSource dest) throws IOException {
		// the paths themselves: renaming a link renames the link, not its target
		String myName = path;
		String yourName = dest.getAbsolutePath();

		// Only within one server account: the rename runs on this server, so a
		// destination on another server used to rename to its path here.
		if( !(dest instanceof SftpFileSource) || !((SftpFileSource) dest).factory.isSameFileSystem(factory)) {
			return false;
		}
		SftpFileSource fs = (SftpFileSource) dest;
		boolean ret = false;
		if( exists() && myName.equals(yourName) && !myName.equals("/") ) {
			// as java.io.File: renaming a file to itself is a success that changes nothing
			return true;
		}
		if( exists() && !dest.exists()) {
			if( !(myName.equals("/") || yourName.equals("/") || myName.equals(yourName))) {
				try {
					factory.sftp(c -> { c.rename(myName, yourName); return null; });
					ret = true;
				} catch (IOException e) {
					// as java.io.File.renameTo: a refusal (the directory it goes in isn't there, no
					// permission) is "false", not an exception. This is told apart from a failure of
					// the connection by looking again: if the file is still where it was and the
					// destination still isn't there, the rename didn't happen; anything else is thrown.
					clearAttr();
					fs.clearAttr();
					if( !(exists() && !fs.exists()) ) {
						throw e;
					}
					ret = false;
				} finally {
					fs.clearAttr();
					clearAttr();
				}
			}
		}
		return ret;
	}

	/**
	 * Sets the owner or times of a symbolic link itself (D78), with the server's lsetstat@openssh.com.
	 * SFTP version 3 sets the ids together and the times together, so what isn't asked for is kept from
	 * the link as it is. False where the server doesn't offer it: the link is left as it was rather
	 * than changing what it leads to.
	 *
	 * @param own the link's lstat
	 */
	private synchronized boolean setLinkOwnAttributes(SftpAttributes own, Long uid, Long gid, Long atime, Long mtime) throws IOException {
		boolean pairIds = uid != null || gid != null;
		boolean pairTimes = atime != null || mtime != null;
		boolean done = factory.sftp(c -> {
			if( !c.canSetLinkAttributes()) {
				return false;
			}
			c.setLinkAttributes(path,
					pairIds ? Long.valueOf(uid != null ? uid : own.getUId()) : null,
					pairIds ? Long.valueOf(gid != null ? gid : own.getGId()) : null,
					pairTimes ? Long.valueOf(atime != null ? atime : own.getATime()) : null,
					pairTimes ? Long.valueOf(mtime != null ? mtime : own.getMTime()) : null);
			return true;
		});
		factory.noteChange();
		clearAttr();
		clearOwner();
		return done;
	}

	/** The link's own lstat if this path is a symbolic link, else null. */
	private SftpAttributes linkOwn() throws IOException {
		SftpAttributes own = ownAttr();
		return own != null && own.isLink() ? own : null;
	}

	@Override
	public synchronized  boolean setLastModifiedTime(long time) throws IOException {
		boolean ret = false;
		int time2 = (int)(time/1000);
		SftpAttributes link = linkOwn();
		if( link != null ) {
			return setLinkOwnAttributes(link, null, null, null, (long) time2) && ownAttr().getMTime() == time2;
		}
		try {
			factory.sftp(c -> { c.setModifiedTime(path, time2); return null; });
		} catch (NoSuchFileException e) {
			// as java.io.File.setLastModified: false for a path that doesn't exist (this threw)
			clearAttr();
			return false;
		}
		factory.noteChange();
		attr = null;
		SftpAttributes a = getAttr();   // null if it was deleted meanwhile
		ret = a != null && a.getMTime()==time2;
		
		return ret;
	}

	@Override
	public boolean setReadOnly() throws IOException {
		// as java.io.File.setReadOnly: nobody can write it. (This answered false and did nothing.)
		return changeMode(false, 0222);
	}

	@Override
	public InputStream getInputStream() throws FileNotFoundException,IOException {
		try {
			return new SftpInputStream();
		} catch (IOException e) {
			throw openError(path, e);
		}
	}

	@Override
	public OutputStream getOutputStream() throws IOException {
		return getOutputStream(false);
	}

	@Override
	public OutputStream getOutputStream(boolean append)	throws IOException {
		try {
			return new SftpOutputStream(append);
		} catch (IOException e) {
			throw openError(path, e);
		}
	}

	/**
	 * Opening a file that is missing or not permitted throws
	 * FileNotFoundException, as java.io's streams and RandomAccessFile do
	 * (and as the FileSource methods declare). Other errors pass through.
	 */
	static IOException openError(String path, IOException e) {
		if( e instanceof FileNotFoundException ) {
			return e;
		}
		if( e instanceof NoSuchFileException ) {
			return (IOException) new FileNotFoundException(path+" (No such file or directory)").initCause(e);
		}
		if( e instanceof AccessDeniedException ) {
			return (IOException) new FileNotFoundException(path+" (Permission denied)").initCause(e);
		}
		return e;
	}

	@Override
	public URL toURL() throws MalformedURLException {
		URL ret = null;

		String path = null;

		path = getAbsolutePath();
		if( path == null ) {
			path = "/";
		} else {
			if( !path.startsWith("/")) {
				path = "/"+path;
			}
		}

		String user = factory.getUser();
		if( user == null ) {
			user = "";
		}
		String pw = factory.getPassword();
		if( pw == null ) {
			pw = "";
		}

		int port = factory.getPort();		 
		String host = factory.getHost();
		String portStr = port == SftpFileSourceFactory.DEFAULT_PORT ? "":":"+port;

		//String url = FileSourceFactory.FILE_SOURCE_PROTOCOL+"://"+user+":"+pw+"@"+host+portStr+path+"?"+FileSourceFactory.QUERY_STRING_SOURCE_TYPE+"="+SftpFileSourceFactory.FACTORY_ID;
		String url = FileSourceFactory.FILE_SOURCE_PROTOCOL+"://"+user+"@"+host+portStr+path+"?"+FileSourceFactory.QUERY_STRING_SOURCE_TYPE+"="+SftpFileSourceFactory.FACTORY_ID;

		ret = new URL(url);

		return ret;
	}

	@Override
	public boolean isVersionSupported() throws IOException {
		return false;
	}

	@Override
	public long getVersion() throws IOException {
		return 0;
	}

	@Override
	public long getVersionDate() throws IOException {
		return 0;
	}

	@Override
	public boolean setVersionDate(long time) throws IOException {
		return false;
	}

	@Override
	public boolean setVersion(long version, boolean saveChange) throws IOException {
		return false;
	}

	@Override
	public long getMaxVersion() {
		return 0;
	}

	@Override
	public InputStream getInputStream(long skipTo) throws IOException {
		try {
			return new SftpInputStream(skipTo);
		} catch (IOException e) {
			throw openError(path, e);
		}
	}

	// ---- streams with their own sizes (see StreamOptions)

	/**
	 * BUFFER_SIZE: for the sequential streams, a buffer of that size between the caller and the
	 * SSH library's stream. It is what the caller's reads and writes are served from, and what
	 * a loop that copies the stream should move per call; the library asks the server in
	 * requests of its own size. Without it, the stream is the library's, as always.
	 * <p>
	 * CHUNK_SIZE: for seekable and random access streams, how much one request to the
	 * server reads or writes, and the size of the chunk that is cached.
	 */
	@Override
	public java.util.Set<StreamOption<?>> supportedStreamOptions() {
		return java.util.Set.of(StreamOption.BUFFER_SIZE, StreamOption.CHUNK_SIZE);
	}

	/**
	 * What a stream opened without options uses: the factory's size for both. (It is one value
	 * here, because a chunk is also what one request moves; see SftpFileSourceFactory.getBufferSize.)
	 */
	@Override
	public StreamOptions getStreamDefaults() {
		int size = factory.getBufferSize();
		return StreamOptions.NONE.withBufferSize(size).withChunkSize(size);
	}

	/** The size asked for in options, kept to the factory's limits; 0 if there isn't one. */
	private static int limited(Integer size) {
		return size == null || size <= 0 ? 0 : SftpFileSourceFactory.clampBufferSize(size);
	}

	@Override
	public InputStream getInputStream(StreamOptions options) throws IOException {
		return getInputStream(0, options);
	}

	@Override
	public InputStream getInputStream(long skipTo, StreamOptions options) throws IOException {
		try {
			return new SftpInputStream(skipTo, limited(StreamOptions.orNone(options).get(StreamOption.BUFFER_SIZE)));
		} catch (IOException e) {
			throw openError(path, e);
		}
	}

	@Override
	public OutputStream getOutputStream(boolean append, StreamOptions options) throws IOException {
		try {
			return new SftpOutputStream(append, limited(StreamOptions.orNone(options).get(StreamOption.BUFFER_SIZE)));
		} catch (IOException e) {
			throw openError(path, e);
		}
	}

	@Override
	public ISeekableInputStream getSeekableInputStream(StreamOptions options) throws IOException {
		return new SftpSeekableInputStream(this, limited(StreamOptions.orNone(options).get(StreamOption.CHUNK_SIZE)));
	}

	@Override
	public IRandomAccessStream getRandomAccessStream(String mode, StreamOptions options) throws IOException {
		SftpRandomAccessIoController io = new SftpRandomAccessIoController(this, mode,
				limited(StreamOptions.orNone(options).get(StreamOption.CHUNK_SIZE)));
		try {
			return new FileSourceRandomAccessStream(io, mode);
		} catch (IOException | RuntimeException e) {
			try {
				io.close();
			} catch (Exception e2) {
				e.addSuppressed(e2);
			}
			throw e;
		}
	}

	@Override
	public boolean equals(Object obj) {
		boolean ret = false;
		if (obj instanceof SftpFileSource) {
			SftpFileSource f = (SftpFileSource) obj;
			// the same path on the same server account, consistent with compareTo()
			ret = f.path.equals(path) && f.factory.isSameFileSystem(factory);
		}
		return ret ;
	}

	@Override
	public int hashCode() {
		return path.hashCode();
	}

	@Override
	public String toString() {
		return path;
	}

	@Override
	public void dereferenceChilderen() {
		// nothing to release: directory listings aren't cached
	}

	@Override
	public  synchronized void refresh() throws IOException {
		factory.forgetPaths();
		attr = null;
		exists = null;
		isLink = null;
		linkedTo = null;
		owner = null;
		group = null;
		getAttr();

	}

	@Override
	public String getTitle() throws IOException {
		return factory.getUser()+"@"+factory.getHost()+":"+path;
	}

	@Override
	public FileSource[] listFiles(FileSourceProgress progress) throws IOException {
		return getKids(progress);
	}

	@Override
	public synchronized FileSource getLinkedTo() throws IOException {
		expireIfStale();
		if( isLink == null || (isLink && linkedTo == null)) {
			if( isLink == null ) {
				// not known from a listing (or no longer fresh): ask
				SftpAttributes self = getLinkAttr();
				startClockIfEmpty();
				isLink = self != null && self.isLink();
			}
			if( isLink ) {
				String target = factory.readlink(path);
				if( !target.startsWith("/")) {
					// a relative target is relative to the link's own directory
					String dir = getParent();
					// "/" for a link at the top: not "//target"
					target = (dir == null || dir.equals("/") ? "" : dir) + "/" + target;
				}
				linkedTo = factory.createFileSource(target);
			}
		}
		return isLink ? linkedTo : null;
	}

	/** What the server's readlink says, as stored: nothing is resolved (getLinkedTo() makes a path of it). */
	@Override
	public synchronized String getLinkText() throws IOException {
		expireIfStale();
		if( isLink == null ) {
			SftpAttributes self = getLinkAttr();
			startClockIfEmpty();
			isLink = self != null && self.isLink();
		}
		return isLink ? factory.readlink(path) : null;
	}

	@Override
	public boolean isHidden() {
		return getName().startsWith(".");
	}

	@Override
	/** A read-only stream that can seek; see SftpSeekableInputStream. */
	public ISeekableInputStream getSeekableInputStream() throws IOException {
		return new SftpSeekableInputStream(this);
	}

	/**
	 * Random access in RandomAccessFile's modes: "r" opens read-only; "rw"
	 * (and "rws", "rwd") opens for reading and writing, creating the file if
	 * it doesn't exist.
	 *
	 * @throws FileNotFoundException if the file is a directory, is missing in
	 *         "r" mode, or can't be opened with the requested access
	 */
	@Override
	public IRandomAccessStream getRandomAccessStream(String mode) throws IOException {
		SftpRandomAccessIoController io = new SftpRandomAccessIoController(this, mode);
		try {
			return new FileSourceRandomAccessStream(io, mode);
		} catch (IOException | RuntimeException e) {
			try {
				io.close();
			} catch (Exception e2) {
				e.addSuppressed(e2);
			}
			throw e;
		}
	}

	/**
	 * The file's owner and group. SFTP gives only numeric ids, so the names
	 * come from the ls-style long listing; the factory remembers them from
	 * every listing, so usually this costs nothing. It used to list the file's
	 * own path, which for a directory listed its children and took the first
	 * entry's owner.
	 */
	@Override
	public synchronized FileSourceUser getOwner() throws IOException {
		expireIfStale();
		if( owner == null ) {
			SftpAttributes a = ownAttr();   // a link's own owner (D78)
			if( a == null ) {
				return new FileSourceUser();
			}
			String userName = factory.userName(a.getUId());
			String groupName = factory.groupName(a.getGId());
			if( userName == null || groupName == null ) {
				// look the names up in the directory that lists this file
				String dir = getParent();
				try {
					factory.ls(dir == null ? path : dir);   // remembers every entry's names
				} catch (IOException e) {
					if( !isNoSuchFile(e) && !(e instanceof AccessDeniedException)) {
						throw e;
					}
				}
				userName = factory.userName(a.getUId());
				groupName = factory.groupName(a.getGId());
				if( userName == null || groupName == null ) {
					// so the next file with this owner doesn't list the directory again
					factory.rememberUnknownNames(a.getUId(), a.getGId());
				}
			}
			owner = new FileSourceUser(SftpFileSourceFactory.idAsInt(a.getUId()), userName == null ? ""+a.getUId() : userName,
					SftpFileSourceFactory.idAsInt(a.getGId()), groupName == null ? ""+a.getGId() : groupName);
		}
		return owner;
	}

	@Override
	public synchronized GroupPrincipal getGroup() throws IOException {
		if( group == null ) {
			group = getOwner().getGroup();
		}
		return group;
	}

	/**
	 * Sets and clears permission bits with a single chmod. Keeps the
	 * setuid/setgid/sticky bits (the old code masked them off). Returns false
	 * if the file doesn't exist or the server refuses.
	 * <p>
	 * Starts from the server's current mode, never the cached one: working
	 * from a cached mode would silently undo any change made elsewhere since
	 * it was cached (a lost update).
	 */
	private boolean changeMode(int set, int clear) throws IOException {
		clearAttr();
		SftpAttributes a = getAttr();
		if( a == null ) {
			return false;
		}
		int perm = a.getPermissions() & 07777;
		int mode = (perm | set) & ~clear;
		if( mode != perm ) {
			try {
				factory.sftp(c -> { c.chmod(path, mode); return null; });
			} catch (AccessDeniedException | NoSuchFileException e) {
				return false;
			} finally {
				clearAttr();
			}
		}
		return true;
	}

	private boolean changeMode(boolean on, int bits) throws IOException {
		return on ? changeMode(bits, 0) : changeMode(0, bits);
	}

	@Override
	public boolean setExecutable(boolean b) throws IOException {
		return changeMode(b, 0100);
	}

	@Override
	public boolean setReadable(boolean b) throws IOException {
		return changeMode(b, 0400);
	}

	@Override
	public boolean setWritable(boolean b) throws IOException {
		return changeMode(b, 0200);
	}

	@Override
	public boolean setExecutable(boolean b, boolean ownerOnly) throws IOException {
		return changeMode(b, ownerOnly ? 0100 : 0111);
	}

	@Override
	public boolean setReadable(boolean b, boolean ownerOnly) throws IOException {
		return changeMode(b, ownerOnly ? 0400 : 0444);
	}

	@Override
	public boolean setWritable(boolean b, boolean ownerOnly) throws IOException  {
		return changeMode(b, ownerOnly ? 0200 : 0222);
	}

	@Override
	public boolean setGroupReadable(boolean b) throws IOException {
		return changeMode(b, 0040);
	}

	@Override
	public boolean setGroupWritable(boolean b) throws IOException {
		return changeMode(b, 0020);
	}

	@Override
	public boolean setGroupExecutable(boolean b) throws IOException {
		return changeMode(b, 0010);
	}

	@Override
	public boolean setOtherReadable(boolean b) throws IOException {
		return changeMode(b, 0004);
	}

	@Override
	public boolean setOtherWritable(boolean b) throws IOException {
		return changeMode(b, 0002);
	}

	@Override
	public boolean setOtherExecutable(boolean b) throws IOException {
		return changeMode(b, 0001);
	}

	@Override
	public boolean setOwnerReadable(boolean b) throws IOException {
		return setReadable(b);
	}

	@Override
	public boolean setOwnerWritable(boolean b) throws IOException {
		return setWritable(b);
	}

	@Override
	public boolean setOwnerExecutable(boolean b) throws IOException {
		return setExecutable(b);
	}

	@Override
	public long lastAccessTime() throws IOException {
		SftpAttributes a = ownAttr();   // a link's own time (D78)
		return a == null ? 0 : a.getATime()*1000L;
	}

	@Override
	public long creationTime() throws IOException {
		// not supported
		return 0;
	}

	@Override
	public boolean setLastAccessTime(long time) throws IOException {
		int time2 = (int)(time/1000);
		SftpAttributes link = linkOwn();
		if( link != null ) {
			return setLinkOwnAttributes(link, null, null, (long) time2, null) && ownAttr().getATime() == time2;
		}
		factory.sftp(c -> { c.setAccessTime(path, time2); return null; });
		factory.noteChange();
		attr = null;
		SftpAttributes a = getAttr();   // null if it was deleted meanwhile
		return a != null && a.getATime() == time2;
	}

	@Override
	public boolean setCreateTime(long time) throws IOException {
		// TODO Auto-generated method stub
		return false;
	}

	/** {total, free, available} of the server's file system (statvfs@openssh.com), or null if it doesn't say */
	private long[] space() throws IOException {
		try {
			return factory.sftp(c -> c.statVfs(path));
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}

	/** The size of the server's file system for this path in bytes, if the server offers statvfs@openssh.com; else 0. */
	@Override
	public long getTotalSpace() throws IOException {
		long[] v = space();
		return v == null ? 0L : v[0];
	}

	@Override
	public long getFreeSpace() throws IOException {
		long[] v = space();
		return v == null ? 0L : v[1];
	}

	@Override
	public long getUsableSpace() throws IOException {
		long[] v = space();
		return v == null ? 0L : v[2];
	}

	@Override
	public boolean setGroup(GroupPrincipal group) throws IOException {
		if (group instanceof FileSourceGroup) {
			// (no number: the group is named, and the server says which number that is)
			int gid = ((FileSourceGroup) group).getId() >= 0 ? ((FileSourceGroup) group).getId() : factory.idOf("/etc/group", group.getName(), "group");
			SftpAttributes link = linkOwn();
			if( link != null ) {
				return setLinkOwnAttributes(link, null, (long) gid, null, null);
			}
			factory.sftp(c -> { c.chgrp(path, gid); return null; });
			clearOwner();
			return true;
		}
		return false;
	}

	@Override
	public boolean setOwner(UserPrincipal owner) throws IOException {
		if (owner instanceof FileSourceUser) {
			// (no number: the user is named, and the server says which number that is)
			int uid = ((FileSourceUser) owner).getId() >= 0 ? ((FileSourceUser) owner).getId() : factory.idOf("/etc/passwd", owner.getName(), "user");
			SftpAttributes link = linkOwn();
			if( link != null ) {
				return setLinkOwnAttributes(link, (long) uid, null, null, null);
			}
			factory.sftp(c -> { c.chown(path, uid); return null; });
			clearOwner();
			return true;
		}
		return false;
	}


	/**
	 * SFTP: locks reach this JVM only; mkdir atomic (the server's mkdir); createNewFile atomic
	 * where the provider can make it so with this server ({@link SftpChannel#createNewIsAtomic()},
	 * asked once per factory; not promised if the server can't be asked); replace isn't atomic
	 * (the default: dest moved aside, then the rename); sync is durable only where the server
	 * offers {@code fsync@openssh.com} and the provider uses it, so it isn't promised; one server,
	 * so operations are applied in one order.
	 * @since 1.1.0
	 */
	@Override
	public us.bringardner.parley.files.FileSourceCapabilities getCapabilities() {
		return us.bringardner.parley.files.FileSourceCapabilities.defaults(getLockScope()).withOrderedOperations(true)
				.withAtomicCreateNewFile(factory.createNewIsAtomic());
	}
}
