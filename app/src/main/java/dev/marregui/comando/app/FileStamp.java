package dev.marregui.comando.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/** A file's time of change and size as comando last wrote or read it; another stamp means someone else wrote it. */
record FileStamp(long modifiedMillis, long size) {

    static FileStamp of(final Path file) throws IOException {
        final BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class);
        return new FileStamp(a.lastModifiedTime().toMillis(), a.size());
    }
}
