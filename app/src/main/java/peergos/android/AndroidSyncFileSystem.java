package peergos.android;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.media.MediaMetadataRetriever;
import android.media.ThumbnailUtils;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.webkit.MimeTypeMap;

import androidx.documentfile.provider.DocumentFile;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import peergos.server.sync.LocalFileSystem;
import peergos.server.sync.StagedFileSystem;
import peergos.server.sync.SyncFilesystem;
import peergos.server.sync.SyncState;
import peergos.server.sync.UnrepresentableNameException;
import peergos.shared.Crypto;
import peergos.shared.crypto.hash.PublicKeyHash;
import peergos.shared.user.fs.AsyncReader;
import peergos.shared.user.fs.Chunk;
import peergos.shared.user.fs.FileWrapper;
import peergos.server.crypto.hash.ScryptJava;
import peergos.shared.user.fs.HashTree;
import peergos.shared.user.fs.MimeTypes;
import peergos.shared.user.fs.ResumeUploadProps;
import peergos.shared.user.fs.Thumbnail;
import peergos.shared.util.Pair;
import peergos.shared.util.Triple;

public class AndroidSyncFileSystem extends StagedFileSystem {
    private static final String ANY_TYPE = "application/octet-stream";

    private final Uri rootUri;
    private final Context context;
    private final Crypto crypto;

    public AndroidSyncFileSystem(Uri rootUri, Context context, Crypto crypto) {
        this.rootUri = rootUri;
        this.context = context;
        this.crypto = crypto;
    }

    @Override
    public long totalSpace() throws IOException {
        return Long.MAX_VALUE / 1_000;
    }

    @Override
    public long freeSpace() throws IOException {
        return Long.MAX_VALUE / 2_000;
    }

    @Override
    public String getRoot() {
        return rootUri.toString();
    }

    @Override
    public Path resolve(String s) {
        return Paths.get(s);
    }

    private Optional<DocumentFile> getByPath(Path p) {
        if (p == null)
            return Optional.ofNullable(DocumentFile.fromTreeUri(context, rootUri));
        Optional<DocumentFile> direct = fileByPath(p);
        if (direct.isPresent())
            return direct;
        List<String> path = new ArrayList<>(p.getNameCount());
        if (! p.toString().isBlank())
            for (int i=0; i < p.getNameCount(); i++)
                path.add(p.getName(i).toString());
        return getDescendant(Optional.ofNullable(DocumentFile.fromTreeUri(context, rootUri)), path);
    }

    /** Walking a path with findFile lists every directory on it, which is a provider query
     *  per entry and the dominant cost of a sync pass. Building the document uri from the
     *  tree is a single query instead. Only files are resolved this way: such a document
     *  cannot list children, and not every provider uses path shaped ids, so anything else
     *  falls back to walking. */
    private Optional<DocumentFile> fileByPath(Path p) {
        if (p.toString().isBlank())
            return Optional.empty();
        for (Path name : p)
            // the id is built by concatenation, so a traversal element would address a
            // document outside the tree the user granted access to
            if (name.toString().equals(".") || name.toString().equals(".."))
                return Optional.empty();
        try {
            String docId = DocumentsContract.getTreeDocumentId(rootUri) + "/" + p;
            Uri uri = DocumentsContract.buildDocumentUriUsingTree(rootUri, docId);
            String[] columns = {DocumentsContract.Document.COLUMN_MIME_TYPE};
            try (Cursor c = context.getContentResolver().query(uri, columns, null, null, null)) {
                if (c == null || ! c.moveToFirst())
                    return Optional.empty();
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(0)))
                    return Optional.empty();
            }
            return Optional.ofNullable(DocumentFile.fromSingleUri(context, uri));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private Optional<DocumentFile> getDescendant(Optional<DocumentFile> d, List<String> path) {
        if (d.isEmpty())
            return Optional.empty();
        if (path.size() == 0)
            return d;
        if (path.size() == 1)
            return Optional.ofNullable(findChild(d.get(), path.get(0)));
        return getDescendant(Optional.ofNullable(findChild(d.get(), path.get(0))), path.subList(1, path.size()));
    }

    private static final class Child {
        final String docId, name, mimeType;
        final long size, modified;

        Child(String docId, String name, String mimeType, long size, long modified) {
            this.docId = docId;
            this.name = name;
            this.mimeType = mimeType;
            this.size = size;
            this.modified = modified;
        }

        boolean isFile() {
            return ! DocumentsContract.Document.MIME_TYPE_DIR.equals(mimeType) && mimeType != null && ! mimeType.isEmpty();
        }
    }

    /** DocumentFile queries the provider again for each property of each child, so reading a folder of a
     *  thousand photos through it, or finding one name in it with findFile, takes seconds. */
    private List<Child> children(DocumentFile dir) {
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(rootUri, DocumentsContract.getDocumentId(dir.getUri()));
        String[] columns = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED};
        List<Child> res = new ArrayList<>();
        try (Cursor c = context.getContentResolver().query(kids, columns, null, null, null)) {
            if (c == null)
                return res;
            while (c.moveToNext())
                res.add(new Child(c.getString(0), c.getString(1), c.getString(2),
                        c.isNull(3) ? 0 : c.getLong(3), c.isNull(4) ? 0 : c.getLong(4)));
        }
        return res;
    }

    /** listFiles only reads document ids, so it is a single query */
    private static Map<String, DocumentFile> byDocumentId(DocumentFile dir) {
        Map<String, DocumentFile> res = new HashMap<>();
        for (DocumentFile kid : dir.listFiles())
            res.put(DocumentsContract.getDocumentId(kid.getUri()), kid);
        return res;
    }

    private DocumentFile findChild(DocumentFile dir, String name) {
        Optional<Child> kid = children(dir).stream().filter(c -> name.equals(c.name)).findFirst();
        return kid.map(c -> byDocumentId(dir).get(c.docId)).orElse(null);
    }

    @Override
    public boolean exists(Path p) {
        Optional<DocumentFile> file = getByPath(p);
        return file.isPresent() && file.get().exists();
    }

    /** The sync has no skip for a folder, and one recorded as made but missing here would be taken for a local
     *  delete, so a folder the storage can't hold has to fail the pass. */
    @Override
    public void mkdirs(Path p) {
        try {
            createDirs(p);
        } catch (UnrepresentableNameException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A provider names a new folder itself, and replaces characters its storage can't hold. A folder under another
     *  name is removed again: whatever goes in it is looked for under the name asked for, and the next pass would
     *  make another. */
    private synchronized void createDirs(Path p) throws UnrepresentableNameException {
        if (p == null || p.getNameCount() == 0 || p.toString().isEmpty()) // base dir
            return;
        Path parent = p.getParent();
        if (! exists(parent))
            createDirs(parent);
        if (! exists(p)) {
            DocumentFile parentDir = getByPath(parent).get();
            String ourName = p.getFileName().toString();
            DocumentFile subDir = findChild(parentDir, ourName);
            if (subDir == null) {
                DocumentFile created = parentDir.createDirectory(ourName);
                if (created != null && ! ourName.equals(created.getName())) {
                    String given = created.getName();
                    created.delete();
                    throw new UnrepresentableNameException("Couldn't create " + ourName + " in the synced folder: its storage named it " + given);
                }
            }
        }
    }

    @Override
    public boolean canCreate(Path p) {
        for (Path dir = p.getParent(); dir != null && ! dir.toString().isEmpty(); dir = dir.getParent()) {
            Optional<DocumentFile> f = getByPath(dir);
            if (f.isPresent() && f.get().exists())
                return f.get().isDirectory();
        }
        return true;
    }

    @Override
    public void delete(Path p) {
        getByPath(p).ifPresent(DocumentFile::delete);
    }

    @Override
    public void moveTo(Path src, Path dest) {
        Optional<DocumentFile> srcFile = getByPath(src);
        if (srcFile.isEmpty())
            throw new IllegalStateException("Local file doesn't exist: " + src);
        if (Objects.equals(src.getParent(), dest.getParent())) {
            rename(srcFile.get(), dest.getFileName().toString());
        } else {
            try {
                AsyncReader reader = getBytes(src, 0);
                createDirs(dest.getParent());
                setBytes(dest, 0, reader, srcFile.get().length(), Optional.empty(), Optional.empty(), Optional.empty(), ResumeUploadProps.random(crypto), () -> false, p -> {});
                force(dest);
                srcFile.get().delete();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /** A file found from its path is a single document, which DocumentFile can't rename, but its provider can. The
     *  provider replaces characters its storage can't hold, and the file is then put back, as the sync would look
     *  for it under the name asked for. Shared storage is case-insensitive, and the platform's providers number a
     *  name that is taken (FileUtils.buildUniqueFile), by the file itself too, so a change of case alone goes by way
     *  of another name. */
    private void rename(DocumentFile f, String name) {
        String oldName = f.getName();
        try {
            Uri from = f.getUri();
            boolean caseOnly = oldName != null && ! oldName.equals(name) && oldName.equalsIgnoreCase(name);
            if (caseOnly) {
                from = DocumentsContract.renameDocument(context.getContentResolver(), from, name + ".sync-renaming");
                if (from == null)
                    throw new IllegalStateException("Couldn't rename " + f.getUri() + " to " + name);
            }
            Uri renamed = null;
            try {
                renamed = DocumentsContract.renameDocument(context.getContentResolver(), from, name);
            } finally {
                // left under the name in between, a file changed on the other side before the next pass is synced
                // back under it
                if (renamed == null && caseOnly)
                    putBack(from, name + ".sync-renaming", oldName);
            }
            if (renamed == null)
                throw new IllegalStateException("Couldn't rename " + f.getUri() + " to " + name);
            String given = DocumentFile.fromSingleUri(context, renamed).getName();
            if (! name.equals(given)) {
                String now = putBack(renamed, given, oldName);
                throw new UncheckedIOException(new UnrepresentableNameException("Couldn't rename " + oldName + " to " + name +
                        " in the synced folder: its storage named it " + given + (Objects.equals(oldName, now) ? "" : ", and it is now " + now)));
            }
        } catch (FileNotFoundException e) {
            throw new IllegalStateException("Couldn't rename " + f.getUri() + " to " + name, e);
        }
    }

    /** Renames a file back as far as it can, without hiding the error that led here: the name it has after */
    private String putBack(Uri file, String current, String oldName) {
        try {
            Uri back = DocumentsContract.renameDocument(context.getContentResolver(), file, oldName);
            if (back != null)
                return DocumentFile.fromSingleUri(context, back).getName();
        } catch (Exception e) {
            System.err.println("Couldn't rename " + current + " back to " + oldName + ": " + e);
        }
        return current;
    }

    @Override
    public long getLastModified(Path p) {
        return getByPath(p).orElseThrow(() -> new IllegalStateException("Absent file: " + p)).lastModified();
    }

    @Override
    public void setModificationTime(Path p, long time) {
    }

    @Override
    public void setHash(Path p, HashTree hashTree, long fileSize) {

    }

    @Override
    public void setHashes(List<Triple<String, FileWrapper, HashTree>> toUpdate) {

    }

    @Override
    public long size(Path p) {
        return getByPath(p).orElseThrow(() -> new IllegalStateException("Absent file: " + p)).length();
    }

    @Override
    public void truncate(Path p, long size) throws IOException {
        DocumentFile f = getByPath(p).orElseThrow(() -> new IllegalStateException("Absent file: " + p));
        long current = f.length();
        if (current < size)
            return;
        try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(f.getUri(), "rw");
             FileOutputStream fout = new FileOutputStream(pfd.getFileDescriptor())) {
            fout.getChannel().truncate(size);
        }
    }

    @Override
    public Optional<LocalDateTime> setBytes(Path p,
                                            long fileOffset,
                                            AsyncReader reader,
                                            long size,
                                            Optional<HashTree> hash,
                                            Optional<LocalDateTime> modified,
                                            Optional<Thumbnail> thumb,
                                            ResumeUploadProps props,
                                            Supplier<Boolean> isCancelled,
                                            Consumer<String> progress) throws IOException {
        long lastModified;
        Optional<DocumentFile> existingFile = getByPath(p);
        String filename = p.getFileName().toString();
        if (existingFile.isEmpty() || ! existingFile.get().exists()) {
            Path parentPath = p.getParent();
            if (! exists(parentPath)) {
                createDirs(parentPath);
            }
            DocumentFile parent = getByPath(parentPath).orElseThrow(() -> new IllegalStateException("Absent dir: " + parentPath));
            DocumentFile file = createNamed(parent, filename);
            try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(file.getUri(), "w");
                 FileOutputStream fout = new FileOutputStream(pfd.getFileDescriptor())) {
                long prefix = 0;
                byte[] buf = new byte[1024*1024];
                while (prefix < fileOffset) {
                    int zeroes = (int) Math.min(buf.length, fileOffset - prefix);
                    fout.write(buf, 0, zeroes);
                    prefix += zeroes;
                }
                long written = 0;
                while (written < size) {
                    if (isCancelled.get())
                        throw new IllegalStateException("Download cancelled!");
                    int read = reader.readIntoArray(buf, 0, (int) Math.min(buf.length, size - written)).join();
                    if (read <= 0)
                        throw new EOFException("The source of " + filename + " ended " + (size - written) + " bytes early");
                    fout.write(buf, 0, read);
                    written += read;
                    if (written >= 1024*1024)
                        progress.accept("Downloaded " + (written/1024/1024) + " / " + (size / 1024/1024) + " MiB of " + filename);
                }
            } catch (IOException | RuntimeException | Error e) {
                // made here, so all it holds is what this wrote: left, the next pass would take it for the file
                file.delete();
                throw e;
            }
            lastModified = file.lastModified();
        } else {
            DocumentFile existing = existingFile.get();
            try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(existing.getUri(), "rw");
                 FileOutputStream fout = new FileOutputStream(pfd.getFileDescriptor())) {
                fout.getChannel().position(fileOffset);
                byte[] buf = new byte[1024*1024];
                long written = 0;
                while (written < size) {
                    if (isCancelled.get())
                        throw new IllegalStateException("Download cancelled!");
                    int read = reader.readIntoArray(buf, 0, (int) Math.min(buf.length, size - written)).join();
                    if (read <= 0)
                        throw new EOFException("The source of " + filename + " ended " + (size - written) + " bytes early");
                    fout.write(buf, 0, read);
                    written += read;
                    if (written >= 1024*1024)
                        progress.accept("Downloaded " + (written/1024/1024) + " / " + (size / 1024/1024) + " MiB of " + filename);
                }
            }
            lastModified = existing.lastModified();
        }
        return Optional.of(LocalDateTime.ofInstant(Instant.ofEpochMilli(lastModified), ZoneOffset.UTC));
    }

    /** What is written or moved is only in memory for a while, and a power cut loses it unless it is forced to the
     *  storage. The sync state is kept through one, so a file it says is synced has to be too: left empty, it would be
     *  taken for a change made here, and replace the one in Drive. */
    private void force(Path p) throws IOException {
        DocumentFile file = getByPath(p).orElseThrow(() -> new FileNotFoundException("Absent file: " + p));
        try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(file.getUri(), "r")) {
            Os.fsync(pfd.getFileDescriptor());
        } catch (ErrnoException e) {
            // what some providers open, such as a pipe, can't be forced
            if (e.errno != OsConstants.EINVAL)
                throw new IOException("Couldn't force " + p + " to the storage", e);
        }
    }

    /** Each copy gets a folder of its own, holding a file with the target's name, so it can be moved into place */
    private Path partialCopyDir(Path p) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(p.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash)
                hex.append(String.format("%02x", b));
            return Paths.get(LocalFileSystem.PARTIAL_COPIES_DIR, hex.toString());
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    protected Path partialCopy(Path p) throws IOException {
        Path dir = partialCopyDir(p);
        Path partial = dir.resolve(p.getFileName().toString());
        if (exists(partial))
            return partial;
        Optional<DocumentFile> target = getByPath(p);
        if (target.isEmpty() || ! target.get().exists() || ! target.get().isFile()) {
            // the first write creates it
            createDirs(dir);
            return partial;
        }
        // copied into another folder first, so a copy cut short isn't taken for the start of the download. Renaming
        // a file could change its extension to suit its type, but a folder's name is left alone.
        Path tmpDir = Paths.get(dir + ".tmp");
        delete(dir);
        delete(tmpDir);
        try (AsyncReader reader = getBytes(p, 0)) {
            setBytes(tmpDir.resolve(p.getFileName().toString()), 0, reader, target.get().length(), Optional.empty(),
                    Optional.empty(), Optional.empty(), ResumeUploadProps.random(crypto), () -> false, x -> {});
        }
        force(tmpDir.resolve(p.getFileName().toString()));
        DocumentFile copied = getByPath(tmpDir).orElseThrow(() -> new FileNotFoundException("Couldn't copy " + p));
        if (! copied.renameTo(dir.getFileName().toString()))
            throw new IOException("Couldn't move the copy of " + p + " into place");
        return partial;
    }

    @Override
    protected void completeCopy(Path p, List<Pair<Long, Long>> ranges, long size) throws IOException {
        // the copy is of all of the file, cut to size as it was written
        Path dir = partialCopyDir(p);
        String name = p.getFileName().toString();
        DocumentFile partial = getByPath(dir.resolve(name)).orElseThrow(() -> new FileNotFoundException("No copy of " + p));
        DocumentFile partialDir = getByPath(dir).orElseThrow(() -> new FileNotFoundException("No copy of " + p));
        Path parentPath = p.getParent() == null ? Paths.get("") : p.getParent();
        createDirs(parentPath);
        DocumentFile parent = getByPath(parentPath).orElseThrow(() -> new IllegalStateException("Absent dir: " + parentPath));
        // its contents before it takes the name, and the name after
        force(dir.resolve(name));
        // there is no replacing move, but a download missing its target is downloaded again, as its source changed
        delete(p);
        Uri moved = null;
        try {
            moved = DocumentsContract.moveDocument(context.getContentResolver(), partial.getUri(), partialDir.getUri(), parent.getUri());
        } catch (Exception e) {
            // not every provider can move documents
        }
        if (moved == null) {
            try (AsyncReader reader = getBytes(dir.resolve(name), 0)) {
                setBytes(p, 0, reader, partial.length(), Optional.empty(), Optional.empty(), Optional.empty(),
                        ResumeUploadProps.random(crypto), () -> false, x -> {});
            }
        } else {
            DocumentFile placed = DocumentFile.fromSingleUri(context, moved);
            if (placed != null && ! name.equals(placed.getName()))
                rename(placed, name);
        }
        force(p);
        discardCopy(p);
    }

    @Override
    protected void discardCopy(Path p) {
        delete(partialCopyDir(p));
    }

    @Override
    public void discardCopies() {
        delete(Paths.get(LocalFileSystem.PARTIAL_COPIES_DIR));
    }

    private InputStream getInputStream(DocumentFile file) {
        try {
            return context.getContentResolver().openInputStream(file.getUri());
        } catch (FileNotFoundException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public AsyncReader getBytes(Path p, long fileOffset) throws IOException {
        DocumentFile file = getByPath(p).orElseThrow(() -> new FileNotFoundException("Absent file: " + p));
        return new AndroidAsyncReader(getInputStream(file), () -> getInputStream(file)).seek(fileOffset).join();
    }

    @Override
    public void uploadSubtree(Stream<FileWrapper.FolderUploadProperties> directories) {
        byte[] buf = new byte[1024 * 1024];
        directories.forEach(forDir -> {
            mkdirs(forDir.path());
            DocumentFile dir = getByPath(forDir.path()).orElseThrow(() -> new IllegalStateException("Absent file: " + forDir));
            for (FileWrapper.FileUploadProperties file : forDir.files) {
                byte[] start = new byte[(int)Math.min(1024L, file.length)];
                AsyncReader reader = file.fileData.get();
                reader.readIntoArray(start, 0, start.length).join();
                String mimeType = MimeTypes.calculateMimeType(start, file.filename);
                DocumentFile kid = dir.createFile(mimeType, file.filename);
                try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(kid.getUri(), "w");
                     FileOutputStream fout = new FileOutputStream(pfd.getFileDescriptor())) {
                    long written = start.length;
                    fout.write(start);
                    while (written < file.length) {
                        int read = reader.readIntoArray(buf, 0, (int) Math.min(buf.length, file.length - written)).join();
                        if (read <= 0)
                            throw new EOFException("The source of " + file.filename + " ended " + (file.length - written) + " bytes early");
                        fout.write(buf, 0, read);
                        written += read;
                    }
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        });
    }

    /** A new empty file in dir, under exactly the name asked for.
     *
     *  A provider names a new document itself: it adds the type's extension to a name whose own extension does
     *  not go with the type (Report.DOCX, read as a zip, becomes Report.DOCX.zip), and replaces characters its
     *  storage can't hold (a:b.txt becomes a_b.txt). Everything after finds the file by its name - the copy being
     *  put in place, the next sync - so a file under another name would be lost to it. It is asked for under the
     *  type its own name implies, and failing that as plain bytes, which have no extension to add: the platform's
     *  providers lower-case the extension in their own locale (FileUtils.splitFileName), and in Turkish the I of
     *  .HEIC becomes a dotless i, of no type. A name still changed is one the storage can't hold, or one that
     *  appeared meanwhile, which no name given here can get round: that file is removed again, and the sync is
     *  told what the storage did, so it skips the file. */
    private static DocumentFile createNamed(DocumentFile dir, String name) throws IOException {
        String type = typeOfName(name);
        DocumentFile file = createFile(dir, type, name);
        if (! name.equals(file.getName()) && ! type.equals(ANY_TYPE)) {
            file.delete();
            file = createFile(dir, ANY_TYPE, name);
        }
        if (! name.equals(file.getName())) {
            String given = file.getName();
            file.delete();
            throw new UnrepresentableNameException("Couldn't create " + name + " in the synced folder: its storage named it " + given);
        }
        return file;
    }

    private static DocumentFile createFile(DocumentFile dir, String type, String name) throws FileNotFoundException {
        DocumentFile file = dir.createFile(type, name);
        if (file == null)
            throw new FileNotFoundException("Couldn't create local file: " + name);
        return file;
    }

    /** The type a provider gives a file by its name, which leaves it no reason to change the name. */
    private static String typeOfName(String name) {
        int dot = name.lastIndexOf('.');
        String type = dot < 0 ? null
                : MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        return type != null ? type : ANY_TYPE;
    }

    private Bitmap generateImageThumbnail(Uri uri) {
        Bitmap full;
        try {
            // ImageDecoder turns an image the way its exif orientation says it is shown; BitmapFactory left it as stored
            full = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.getContentResolver(), uri), (decoder, info, source) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                // no more than the thumbnail needs, as a turned image is decoded whole and then turned; a short side
                // of at least 445 keeps extractThumbnail scaling it, as it crops rather than scales one of 400 to 444
                decoder.setTargetSampleSize(Math.max(1, Math.min(info.getSize().getWidth(), info.getSize().getHeight()) / 445));
                // a file still being written gets what there is of it, as BitmapFactory gave it
                decoder.setOnPartialImageListener(e -> e.getError() == ImageDecoder.DecodeException.SOURCE_INCOMPLETE);
            });
        } catch (IOException | IllegalStateException | OutOfMemoryError undecodable) {
            // as BitmapFactory returned null: hwui won't make a bitmap over 2 GB, whatever memory there is, and
            // says so with an IllegalStateException, or with an OutOfMemoryError when an allocation fails
            return null;
        }
        return ThumbnailUtils.extractThumbnail(full, 400, 400);
    }

    private Bitmap generateVideoThumbnail(Uri uri) {
        try (MediaMetadataRetriever retriever = new MediaMetadataRetriever()) {
            retriever.setDataSource(context, uri);

            Bitmap frame = retriever.getScaledFrameAtTime(
                    1_000_000,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    400, 400
            );

            if (frame != null) return frame;

            return retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST);

        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }
    }

    private byte[] compressToWebp(Bitmap bmp) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 100, out);
        return out.toByteArray();
    }

    @Override
    public Optional<Thumbnail> getThumbnail(Path p) {
        Optional<DocumentFile> existing = getByPath(p);
        if (existing.isEmpty()) {
            System.err.println("Thumbnail failure: couldn't get file " + p);
            return Optional.empty();
        }
        DocumentFile file = existing.get();
        String type = file.getType();

        if (type == null || (! type.startsWith("video") && ! type.startsWith("image")))
            return Optional.empty();

        Bitmap image = null;
        try {
            if (type.startsWith("image")) {
                image = generateImageThumbnail(file.getUri());
            } else if (type.startsWith("video")) {
                image = generateVideoThumbnail(file.getUri());
            } else
                return Optional.empty();

            if (image == null) {
                System.err.println("Thumbnail failure: bitmap was null for " + p);
                return Optional.empty();
            }

            byte[] webpBytes = compressToWebp(image);
            try {
                return Optional.of(new Thumbnail("image/webp", webpBytes));
            } catch (IllegalStateException tooBig) {
                // Noise pixels at 400x400 lossy-100 can blow past the 100 KiB
                // Thumbnail cap; AndroidImageThumbnailer uses the same fallback.
                Bitmap small = Bitmap.createScaledBitmap(image, 200, 200, true);
                try {
                    return Optional.of(new Thumbnail("image/webp", compressToWebp(small)));
                } finally {
                    small.recycle();
                }
            }
        } catch (IOException e) {
            e.printStackTrace();
            return Optional.empty();
        }
    }

    @Override
    public HashTree hashFile(Path p, Optional<FileWrapper> meta, String relPath, SyncState syncState, long fileSize, int chunkSize) {
        DocumentFile f = getByPath(p).orElseThrow(() -> new IllegalStateException("Absent file: " + p));
        long size = f.length();
        int nCPUs = Runtime.getRuntime().availableProcessors();

        // The hashing itself is shared with the server: only the way the bytes are opened is
        // android's, which is what the InputStream supplier is for. This used to be a copy of
        // ScryptJava's, which is exactly how a second chunk arithmetic gets to drift.
        List<byte[]> chunkHashes = ScryptJava.parallelHashChunks(() -> {
            try {
                ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(f.getUri(), "r");
                // Ties the fd's lifetime to the stream: leaving the pfd to its finalizer can
                // close the fd during an in-progress read on another thread => EBADF.
                return new ParcelFileDescriptor.AutoCloseInputStream(pfd);
            } catch (FileNotFoundException e) {
                throw new RuntimeException(e);
            }
        }, nCPUs, size, chunkSize, crypto.hasher);
        return HashTree.build(chunkHashes, chunkSize, crypto.hasher).join();
    }

    @Override
    public long filesCount() throws IOException {
        AtomicLong count = new AtomicLong(0);
        DocumentFile root = getByPath(Paths.get("")).orElseThrow(() -> new IllegalStateException("Absent sync root!"));
        if (root == null)
            throw new IllegalStateException("Couldn't retrieve local directory!");
        filesCountRecurse(Paths.get(""), root, count);
        return count.get();
    }

    private void filesCountRecurse(Path p, DocumentFile dir, AtomicLong count) {
        List<Child> kids = children(dir);
        Map<String, DocumentFile> dirs = kids.stream().allMatch(Child::isFile) ? Collections.emptyMap() : byDocumentId(dir);
        kids.parallelStream().forEach(kid -> {
            if (isPartialCopies(p, kid))
                return;
            if (kid.isFile()) {
                count.incrementAndGet();
            } else {
                DocumentFile subDir = dirs.get(kid.docId);
                if (subDir != null)
                    filesCountRecurse(p.resolve(kid.name), subDir, count);
            }
        });
    }

    @Override
    public Optional<PublicKeyHash> applyToSubtree(Consumer<FileProps> onFile, Consumer<FileProps> onDir, boolean parallel) throws IOException {
        DocumentFile root = getByPath(Paths.get("")).orElseThrow(() -> new IllegalStateException("Absent sync root!"));
        if (root == null)
            throw new IllegalStateException("Couldn't retrieve local directory!");
        applyToSubtree(Paths.get(""), root, onFile, onDir, parallel);
        return Optional.empty();
    }

    private static boolean isPartialCopies(Path dir, Child kid) {
        return dir.toString().isEmpty() && LocalFileSystem.PARTIAL_COPIES_DIR.equals(kid.name);
    }

    public void applyToSubtree(Path p, DocumentFile dir, Consumer<FileProps> onFile, Consumer<FileProps> onDir, boolean parallel) {
        List<Child> kids = children(dir);
        Map<String, DocumentFile> dirs = kids.stream().allMatch(Child::isFile) ? Collections.emptyMap() : byDocumentId(dir);
        // Sequential during the first sync for this pair — parallel siblings race on
        // mkdir/cryptree updates for a shared parent and stall progress with CAS
        // exceptions. Switch to parallel once an initial sync has completed.
        java.util.stream.Stream<Child> stream = parallel
                ? kids.parallelStream()
                : kids.stream();
        stream.forEach(kid -> {
            if (isPartialCopies(p, kid))
                return;
            FileProps props = new FileProps(p.resolve(kid.name).toString(), kid.modified, kid.size, Optional.empty());
            if (kid.isFile()) {
                onFile.accept(props);
            } else {
                onDir.accept(props);
                DocumentFile subDir = dirs.get(kid.docId);
                if (subDir != null)
                    applyToSubtree(p.resolve(kid.name), subDir, onFile, onDir, parallel);
            }
        });
    }
}
