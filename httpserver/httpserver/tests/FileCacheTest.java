package server;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Unit test for FileCache (no server needed, no JUnit needed).
 *   javac -d out src/server/*.java tests/FileCacheTest.java
 *   java -cp out server.FileCacheTest
 */
public class FileCacheTest {

    static int pass = 0, fail = 0;

    static void check(String name, Object expected, Object actual) {
        if (expected.equals(actual)) { System.out.println("PASS  " + name); pass++; }
        else { System.out.println("FAIL  " + name + "  (expected " + expected + ", got " + actual + ")"); fail++; }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("cachetest");
        Path a = write(dir, "a.bin", 100), b = write(dir, "b.bin", 100),
             c = write(dir, "c.bin", 100), d = write(dir, "d.bin", 100);

        // Limit 250 bytes = room for only 2 files of 100 bytes. gzip off so sizes are exact.
        FileCache cache = new FileCache(new CacheConfig(true, 250, 1000, 60, true, false));

        System.out.println("== LRU eviction ==");
        cache.get(a); cache.get(b);
        check("2 entries after loading a, b", 2, cache.entries());
        cache.get(c);                                  // over the limit -> evict a (oldest)
        check("still 2 entries after c", 2, cache.entries());
        check("bytes used stays under limit", true, cache.bytesUsed() <= 250);
        cache.resetStats();
        cache.get(b);                                  // b is cached -> hit, and now most recent
        check("b is a hit", 1L, cache.hits());
        cache.get(a);                                  // a was evicted -> miss; evicts c (now oldest)
        check("a was evicted (miss)", 1L, cache.misses());
        cache.get(b);
        check("b survived because it was used recently", 2L, cache.hits());
        cache.get(c);
        check("c was evicted instead", 2L, cache.misses());

        System.out.println("== Invalidation ==");
        cache.resetStats();
        CachedFile before = cache.get(d);
        Files.write(d, new byte[120]);                 // change size
        Files.setLastModifiedTime(d, java.nio.file.attribute.FileTime.fromMillis(before.lastModified() + 5000));
        CachedFile after = cache.get(d);
        check("changed file is reloaded", 120, after.data().length);
        check("ETag changed", false, before.etag().equals(after.etag()));

        System.out.println("== Cache disabled ==");
        FileCache off = new FileCache(new CacheConfig(false, 250, 1000, 60, true, false));
        off.get(a); off.get(a); off.get(a);
        check("disabled cache: every request is a miss", 3L, off.misses());
        check("disabled cache stores nothing", 0, off.entries());

        System.out.println("== Many threads at once ==");
        List<Path> filesList = new ArrayList<>();
        for (int i = 0; i < 20; i++) filesList.add(write(dir, "f" + i + ".bin", 1000));
        FileCache shared = new FileCache(new CacheConfig(true, 10_000, 5000, 60, true, false)); // fits 10 of 20
        ExecutorService pool = Executors.newFixedThreadPool(16);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int t = 0; t < 16; t++) {
            final int seed = t;
            results.add(pool.submit(() -> {
                for (int i = 0; i < 5000; i++) {
                    Path p = filesList.get((i * 7 + seed) % filesList.size());
                    if (shared.get(p).data().length != 1000) return false;
                }
                return true;
            }));
        }
        boolean allOk = true;
        for (Future<Boolean> f : results) allOk &= f.get();
        pool.shutdown();
        check("16 threads x 5000 gets, all correct", true, allOk);
        check("hits + misses = 80000", 80000L, shared.hits() + shared.misses());
        check("never over the size limit", true, shared.bytesUsed() <= 10_000);
        check("byte counter matches entries", (long) shared.entries() * 1000, shared.bytesUsed());

        System.out.println("\n" + pass + " passed, " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }

    static Path write(Path dir, String name, int size) throws Exception {
        Path p = dir.resolve(name);
        Files.write(p, new byte[size]);
        return p;
    }
}
