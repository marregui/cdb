package dev.marregui.cdb.internal.store.files;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;

/**
 * The one folder {@code read_parquet} and {@code read_csv} read from. A path is relative to it, and every step of the
 * path is followed on disk: a symbolic link that leaves the folder is refused with the same words whether or not its
 * target exists, so a client learns nothing about the rest of the disk. Thread-safe.
 */
public final class ExternalFiles {

    // the most files one pattern reads: each file's schema is read before the statement runs, about a year of hourly
    // files; not measured
    private static final int MAX_FILES = 10_000;

    private final Path folder;
    // the files open now, across every statement
    private final AtomicInteger openFiles = new AtomicInteger();

    private ExternalFiles(final Path folder) {
        this.folder = folder;
    }

    /** {@code folder}, refused when it is missing, is the store's {@code root}, holds it or sits in it. */
    public static ExternalFiles of(final Path folder, final Path root) throws IOException {
        final Path real;
        try {
            real = folder.toRealPath();
        } catch (final IOException failure) {
            throw new CdbException("cannot open files folder [filesDir=" + folder + ']', failure);
        }
        if (!Files.isDirectory(real)) {
            throw new CdbException("cannot open files folder that is no directory [filesDir=" + folder + ']', -1);
        }
        final Path realRoot = root.toRealPath();
        if (real.startsWith(realRoot) || realRoot.startsWith(real)) {
            throw new CdbException("refuse files folder that shares files with the data root [filesDir=" + folder
                    + ", root=" + root + ']', -1);
        }
        return new ExternalFiles(real);
    }

    /**
     * The files {@code path} names, in name order: one, or with {@code *} in its last part every file of that folder it
     * matches. As in a shell, {@code *} matches a leading dot only when the pattern starts with one.
     */
    public List<ExternalFile> find(final String path, final int pos) {
        final Path relative;
        try {
            relative = Path.of(path);
        } catch (final InvalidPathException _) {
            throw outside(path, pos);
        }
        if (path.isEmpty() || relative.isAbsolute() || relative.getNameCount() == 0) {
            throw outside(path, pos);
        }
        for (final Path part : relative) {
            if ("..".equals(part.toString())) {
                throw outside(path, pos);
            }
        }
        Path current = folder;
        final int last = relative.getNameCount() - 1;
        for (int i = 0; i < last; i++) {
            final String part = relative.getName(i).toString();
            if (part.indexOf('*') >= 0) {
                throw new CdbException("refuse pattern outside the last part of a path [path=" + path + ']', pos);
            }
            current = follow(current, part, false, path, pos);
        }
        final String name = relative.getName(last).toString();
        if (name.indexOf('*') >= 0) {
            return match(current, relative.getParent(), name, path, pos);
        }
        final ExternalFile file = regular(follow(current, name, false, path, pos), path, path, pos);
        if (file == null) {
            throw new CdbException("cannot read path that is no file [path=" + path + ']', pos);
        }
        return List.of(file);
    }

    /** The files open now. */
    @TestOnly
    public int openFiles() {
        return openFiles.get();
    }

    // greedy with one point to return to, so a pattern of many stars costs at most the product of the two lengths
    private static boolean matches(final String pattern, final String name) {
        int p = 0;
        int n = 0;
        int star = -1;
        int resume = 0;
        while (n < name.length()) {
            if (p < pattern.length() && pattern.charAt(p) == '*') {
                star = p++;
                resume = n;
            } else if (p < pattern.length() && pattern.charAt(p) == name.charAt(n)) {
                p++;
                n++;
            } else if (star >= 0) {
                p = star + 1;
                n = ++resume;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') {
            p++;
        }
        return p == pattern.length();
    }

    private static CdbException missing(final String path, final int pos) {
        return new CdbException("cannot find file [path=" + path + ']', pos);
    }

    private static CdbException outside(final String path, final int pos) {
        return new CdbException("refuse path outside the files folder [path=" + path + ']', pos);
    }

    // one step down from a real folder; a link's target must be in the files folder, a dangling link is no different.
    // `listed` for a name the folder's listing gave
    private Path follow(
            final Path parent,
            final String name,
            final boolean listed,
            final String path,
            final int pos
    ) {
        final Path next = parent.resolve(name);
        try {
            if (!Files.readAttributes(next, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isSymbolicLink()) {
                // the name as the disk spells it, where the file system ignores case: macOS lists the folder for it, so
                // a pattern of thousands of files must not ask for each
                return listed ? next : next.toRealPath(LinkOption.NOFOLLOW_LINKS);
            }
        } catch (final IOException _) {
            throw missing(path, pos);
        }
        final Path target;
        try {
            target = next.toRealPath();
        } catch (final IOException _) {
            throw outside(path, pos);
        }
        if (!target.startsWith(folder)) {
            throw outside(path, pos);
        }
        return target;
    }

    // `given` is the folder as the path names it, null for the files folder itself
    private List<ExternalFile> match(
            final Path parent,
            final Path given,
            final String pattern,
            final String path,
            final int pos
    ) {
        final List<String> names = new ArrayList<>();
        try (final DirectoryStream<Path> entries = Files.newDirectoryStream(parent)) {
            for (final Path entry : entries) {
                final String name = entry.getFileName().toString();
                if ((name.charAt(0) != '.' || pattern.charAt(0) == '.') && matches(pattern, name)) {
                    names.add(name);
                    if (names.size() > MAX_FILES) {
                        throw new CdbException("refuse pattern that matches too many files [path=" + path + ", limit="
                                + MAX_FILES + ']', pos);
                    }
                }
            }
        } catch (final NoSuchFileException | NotDirectoryException _) {
            throw missing(path, pos);
        } catch (final IOException | DirectoryIteratorException failure) {
            throw new CdbException("cannot list files [path=" + path + ']', failure);
        }
        names.sort(Comparator.naturalOrder());
        final String prefix = given == null ? "" : given + "/";
        final List<ExternalFile> files = new ArrayList<>(names.size());
        for (final String name : names) {
            final ExternalFile file =
                    regular(follow(parent, name, true, prefix + name, pos), prefix + name, path, pos);
            if (file != null) {
                files.add(file);
            }
        }
        if (files.isEmpty()) {
            throw missing(path, pos);
        }
        return List.copyOf(files);
    }

    // null for a folder or a device: only a regular file is read
    private ExternalFile regular(final Path real, final String name, final String path, final int pos) {
        try {
            final BasicFileAttributes attributes =
                    Files.readAttributes(real, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attributes.isRegularFile() ? new ExternalFile(name, real, attributes, openFiles) : null;
        } catch (final IOException _) {
            throw missing(path, pos);
        }
    }
}
