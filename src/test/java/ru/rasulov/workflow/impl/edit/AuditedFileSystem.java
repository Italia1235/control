package ru.rasulov.workflow.impl.edit;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.ProviderMismatchException;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A file system over another one (in tests, an in-memory Jimfs) that writes down every access to a path and can make
 * chosen accesses fail. Everything that {@code Files} does goes through its provider, and {@code Path.toRealPath} is
 * recorded on the path itself, so a test can say "this file system was not asked at all" or "this file was never opened".
 * The recorded paths are those of the underlying file system.
 */
final class AuditedFileSystem extends FileSystem {

    /** One access: the operation ({@code newInputStream}, {@code readAttributes}, {@code toRealPath}, ...) and its path. */
    record Call(String operation, Path path) { }

    private record Fault(String operation, Path path, IOException failure) { }

    private final FileSystem delegate;
    private final Provider provider = new Provider();
    private final List<Call> calls = new ArrayList<Call>();
    private final List<Fault> faults = new ArrayList<Fault>();
    private final List<Fault> readFaults = new ArrayList<Fault>();

    AuditedFileSystem(FileSystem delegate) {
        this.delegate = delegate;
    }

    /** The path of the underlying file system, as seen through this one. */
    Path wrap(Path underlying) {
        return new AuditedPath(underlying);
    }

    /** Every access since the last {@link #clear()}, in order. */
    List<Call> calls() {
        return calls;
    }

    void clear() {
        calls.clear();
    }

    /** The next {@code operation} on this path fails with this exception. */
    void failOn(String operation, Path underlying, IOException failure) {
        faults.add(new Fault(operation, underlying, failure));
    }

    /** Opening this path works, but reading from the stream fails with this exception. */
    void failReadingOf(Path underlying, IOException failure) {
        readFaults.add(new Fault("read", underlying, failure));
    }

    private void access(String operation, Path underlying) throws IOException {
        calls.add(new Call(operation, underlying));
        for (Fault fault : faults) {
            if (fault.operation().equals(operation) && fault.path().equals(underlying)) throw fault.failure();
        }
    }

    private static Path unwrap(Path path) {
        if (!(path instanceof AuditedPath audited)) throw new ProviderMismatchException();
        return audited.underlying;
    }

    // ---- the file system ----------------------------------------------------------------------------------------

    @Override public FileSystemProvider provider() { return provider; }
    @Override public void close() { }
    @Override public boolean isOpen() { return delegate.isOpen(); }
    @Override public boolean isReadOnly() { return delegate.isReadOnly(); }
    @Override public String getSeparator() { return delegate.getSeparator(); }
    @Override public Iterable<FileStore> getFileStores() { return delegate.getFileStores(); }
    @Override public Set<String> supportedFileAttributeViews() { return delegate.supportedFileAttributeViews(); }
    @Override public PathMatcher getPathMatcher(String syntaxAndPattern) { return delegate.getPathMatcher(syntaxAndPattern); }
    @Override public UserPrincipalLookupService getUserPrincipalLookupService() { return delegate.getUserPrincipalLookupService(); }
    @Override public WatchService newWatchService() throws IOException { throw new UnsupportedOperationException(); }

    @Override
    public Iterable<Path> getRootDirectories() {
        List<Path> roots = new ArrayList<Path>();
        for (Path root : delegate.getRootDirectories()) roots.add(wrap(root));
        return roots;
    }

    @Override
    public Path getPath(String first, String... more) {
        return wrap(delegate.getPath(first, more));
    }

    // ---- the provider -------------------------------------------------------------------------------------------

    private final class Provider extends FileSystemProvider {

        @Override public String getScheme() { return "audited"; }
        @Override public FileSystem newFileSystem(URI uri, Map<String, ?> env) { throw new UnsupportedOperationException(); }
        @Override public FileSystem getFileSystem(URI uri) { throw new UnsupportedOperationException(); }
        @Override public Path getPath(URI uri) { throw new UnsupportedOperationException(); }

        @Override
        public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs)
                throws IOException {
            access("newByteChannel", unwrap(path));
            return delegate.provider().newByteChannel(unwrap(path), options, attrs);
        }

        @Override
        public InputStream newInputStream(Path path, OpenOption... options) throws IOException {
            Path underlying = unwrap(path);
            access("newInputStream", underlying);
            InputStream in = delegate.provider().newInputStream(underlying, options);
            for (Fault fault : readFaults) {
                if (fault.path().equals(underlying)) {
                    in.close();
                    return new InputStream() {
                        @Override public int read() throws IOException { throw fault.failure(); }
                        @Override public int read(byte[] b, int off, int len) throws IOException { throw fault.failure(); }
                    };
                }
            }
            return in;
        }

        @Override
        public DirectoryStream<Path> newDirectoryStream(Path dir, DirectoryStream.Filter<? super Path> filter) throws IOException {
            access("newDirectoryStream", unwrap(dir));
            throw new UnsupportedOperationException();
        }

        @Override
        public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
            access("createDirectory", unwrap(dir));
            delegate.provider().createDirectory(unwrap(dir), attrs);
        }

        @Override
        public void delete(Path path) throws IOException {
            access("delete", unwrap(path));
            delegate.provider().delete(unwrap(path));
        }

        @Override
        public void copy(Path source, Path target, CopyOption... options) throws IOException {
            access("copy", unwrap(source));
            delegate.provider().copy(unwrap(source), unwrap(target), options);
        }

        @Override
        public void move(Path source, Path target, CopyOption... options) throws IOException {
            access("move", unwrap(source));
            delegate.provider().move(unwrap(source), unwrap(target), options);
        }

        @Override
        public boolean isSameFile(Path path, Path other) throws IOException {
            access("isSameFile", unwrap(path));
            return delegate.provider().isSameFile(unwrap(path), unwrap(other));
        }

        @Override
        public boolean isHidden(Path path) throws IOException {
            access("isHidden", unwrap(path));
            return delegate.provider().isHidden(unwrap(path));
        }

        @Override
        public FileStore getFileStore(Path path) throws IOException {
            access("getFileStore", unwrap(path));
            return delegate.provider().getFileStore(unwrap(path));
        }

        @Override
        public void checkAccess(Path path, AccessMode... modes) throws IOException {
            access("checkAccess", unwrap(path));
            delegate.provider().checkAccess(unwrap(path), modes);
        }

        @Override
        public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) {
            calls.add(new Call("getFileAttributeView", unwrap(path)));
            return delegate.provider().getFileAttributeView(unwrap(path), type, options);
        }

        @Override
        public <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type, LinkOption... options)
                throws IOException {
            access("readAttributes", unwrap(path));
            return delegate.provider().readAttributes(unwrap(path), type, options);
        }

        @Override
        public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
            access("readAttributes", unwrap(path));
            return delegate.provider().readAttributes(unwrap(path), attributes, options);
        }

        @Override
        public void setAttribute(Path path, String attribute, Object value, LinkOption... options) throws IOException {
            access("setAttribute", unwrap(path));
            delegate.provider().setAttribute(unwrap(path), attribute, value, options);
        }
    }

    // ---- the path -----------------------------------------------------------------------------------------------

    private final class AuditedPath implements Path {

        private final Path underlying;

        private AuditedPath(Path underlying) {
            this.underlying = underlying;
        }

        private Path wrapOrNull(Path path) {
            return path == null ? null : new AuditedPath(path);
        }

        @Override public FileSystem getFileSystem() { return AuditedFileSystem.this; }
        @Override public boolean isAbsolute() { return underlying.isAbsolute(); }
        @Override public Path getRoot() { return wrapOrNull(underlying.getRoot()); }
        @Override public Path getFileName() { return wrapOrNull(underlying.getFileName()); }
        @Override public Path getParent() { return wrapOrNull(underlying.getParent()); }
        @Override public int getNameCount() { return underlying.getNameCount(); }
        @Override public Path getName(int index) { return wrap(underlying.getName(index)); }
        @Override public Path subpath(int beginIndex, int endIndex) { return wrap(underlying.subpath(beginIndex, endIndex)); }
        @Override public boolean startsWith(Path other) { return other instanceof AuditedPath o && underlying.startsWith(o.underlying); }
        @Override public boolean endsWith(Path other) { return other instanceof AuditedPath o && underlying.endsWith(o.underlying); }
        @Override public Path normalize() { return wrap(underlying.normalize()); }
        @Override public Path resolve(Path other) { return wrap(underlying.resolve(unwrap(other))); }
        @Override public Path relativize(Path other) { return wrap(underlying.relativize(unwrap(other))); }
        @Override public URI toUri() { return underlying.toUri(); }
        @Override public Path toAbsolutePath() { return wrap(underlying.toAbsolutePath()); }

        @Override
        public Path toRealPath(LinkOption... options) throws IOException {
            access("toRealPath", underlying);
            return wrap(underlying.toRealPath(options));
        }

        @Override
        public WatchKey register(WatchService watcher, WatchEvent.Kind<?>[] events, WatchEvent.Modifier... modifiers) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int compareTo(Path other) {
            return underlying.compareTo(unwrap(other));
        }

        @Override
        public Iterator<Path> iterator() {
            List<Path> names = new ArrayList<Path>();
            for (Path name : underlying) names.add(wrap(name));
            return names.iterator();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof AuditedPath o && underlying.equals(o.underlying);
        }

        @Override public int hashCode() { return underlying.hashCode(); }
        @Override public String toString() { return underlying.toString(); }
    }
}
