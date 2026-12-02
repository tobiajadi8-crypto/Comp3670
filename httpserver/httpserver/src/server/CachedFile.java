package server;

/**
 * One file held in memory, plus the metadata HTTP caching needs. Immutable.
 *
 * data         - the raw file bytes
 * gzipData     - gzip-compressed copy, or null if the file type isn't worth compressing
 * lastModified - file's last-modified time in ms (for invalidation and the Last-Modified header)
 * etag         - tag that changes whenever the file changes (for If-None-Match)
 * mimeType     - Content-Type, e.g. "text/html; charset=utf-8"
 */
public final class CachedFile {

    private final byte[] data;
    private final byte[] gzipData;
    private final long lastModified;
    private final String etag;
    private final String mimeType;

    public CachedFile(byte[] data, byte[] gzipData, long lastModified, String etag, String mimeType) {
        this.data = data;
        this.gzipData = gzipData;
        this.lastModified = lastModified;
        this.etag = etag;
        this.mimeType = mimeType;
    }

    public byte[] data() { return data; }
    public byte[] gzipData() { return gzipData; }
    public long lastModified() { return lastModified; }
    public String etag() { return etag; }
    public String mimeType() { return mimeType; }

    /** Memory this entry uses; counted against the cache's size limit. */
    public long sizeInBytes() {
        return data.length + (gzipData == null ? 0 : gzipData.length);
    }
}
