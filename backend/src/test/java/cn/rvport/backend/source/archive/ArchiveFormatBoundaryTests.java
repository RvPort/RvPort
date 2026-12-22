package cn.rvport.backend.source.archive;

import static org.assertj.core.api.Assertions.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.apache.commons.compress.archivers.sevenz.*;
import org.apache.commons.compress.archivers.tar.*;
import org.apache.commons.compress.archivers.zip.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ArchiveFormatBoundaryTests {
    @TempDir Path dir;
    SourceArchiveExtractor extractor=new SourceArchiveExtractor();

    // RAR4 的存储模式，无需外部打包工具。
    void header(OutputStream out, int type, int flags, byte[] data) throws Exception {
        var b=java.nio.ByteBuffer.allocate(7+data.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.putShort((short)0).put((byte)type).putShort((short)flags).putShort((short)b.capacity()).put(data);
        CRC32 crc=new CRC32();
        crc.update(b.array(),2,b.capacity()-2);
        b.putShort(0,(short)crc.getValue());
        out.write(b.array());
    }

    @Test void rarFiltersBeforeExtraction() throws Exception {
        var file=dir.resolve("source.rar");
        try(var out=Files.newOutputStream(file)){
            out.write(HexFormat.of().parseHex("526172211a0700"));
            header(out,0x73,0,new byte[6]);
            for(String name:List.of("app","app/.git/hooks/pre-commit","app/x")){
                boolean folder=name.equals("app");
                byte[] bytes=folder?new byte[0]:"a".getBytes();
                CRC32 crc=new CRC32();crc.update(bytes);
                var b=java.nio.ByteBuffer.allocate(25+name.length()).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                b.putInt(bytes.length).putInt(bytes.length).put((byte)3).putInt((int)crc.getValue())
                    .putInt(0x50210000).put((byte)20).put((byte)0x30).putShort((short)name.length())
                    .putInt(folder?0040755:0100644).put(name.getBytes());
                header(out,0x74,folder?0x80e0:0x8000,b.array());
                out.write(bytes);
            }
            header(out,0x7b,0x4000,new byte[0]);
        }
        var result=extractor.extract(file,"source.rar",dir.resolve("out"));
        assertThat(result.fileCount()).isOne();
        assertThat(dir.resolve("out/app/.git")).doesNotExist();
        assertThat(dir.resolve("out/app/x")).hasContent("a");
    }

    @ParameterizedTest @ValueSource(bytes={TarConstants.LF_LINK,TarConstants.LF_SYMLINK,
            TarConstants.LF_BLK,TarConstants.LF_CHR,TarConstants.LF_FIFO})
    void refusesSpecialTarEntries(byte type) throws Exception {
        Path file=dir.resolve("in.tar.gz");
        try(var tar=new TarArchiveOutputStream(new GZIPOutputStream(Files.newOutputStream(file)))) {
            TarArchiveEntry entry=new TarArchiveEntry("file",type);
            entry.setLinkName("other");
            tar.putArchiveEntry(entry);
            tar.closeArchiveEntry();
        }
        assertThatThrownBy(()->extractor.extract(file,"in.tgz",dir.resolve("out")))
                .isInstanceOf(SourceArchiveException.class);
    }

    @Test void singleMetadataAndEmptyGzipAreNotSources() throws Exception {
        Path file=dir.resolve("input.gz");
        try(var gzip=new GZIPOutputStream(Files.newOutputStream(file))){gzip.finish();}
        for(String name:List.of(".git.gz","empty.gz","other.tar.gzip"))
            assertThatThrownBy(()->extractor.extract(file,name,dir.resolve("out"))).isInstanceOf(SourceArchiveException.class)
                    .extracting("code").isEqualTo(SourceArchiveErrorCode.SOURCE_ARCHIVE_EMPTY);
    }

    @Test void sevenZipAndTarMetadataIgnored() throws Exception {
        Path seven=dir.resolve("s.7z"), tar=dir.resolve("s.tgz");
        try(var z=new SevenZOutputFile(seven.toFile());
            var t=new TarArchiveOutputStream(new GZIPOutputStream(Files.newOutputStream(tar)))) {
            for(String path:List.of("src/.git/config","src/x")) {
                var entry=new SevenZArchiveEntry();
                entry.setName(path);entry.setSize(1);
                z.putArchiveEntry(entry);z.write(97);z.closeArchiveEntry();
                var te=new TarArchiveEntry(path);
                te.setSize(1);
                t.putArchiveEntry(te);t.write(97);t.closeArchiveEntry();
            }
        }
        for(Path file:List.of(seven,tar)){
            var result=extractor.extract(file,file.getFileName().toString(),dir.resolve("out"));
            assertThat(result.fileCount()).isOne();
            assertThat(dir.resolve("out/src/.git")).doesNotExist();
            assertThat(dir.resolve("out/src/x")).hasContent("a");
        }
    }

    @Test void zipLinkInsideIgnoredMetadataIsStillInvalid() throws Exception {
        Path z=dir.resolve("link.zip");
        try(var out=new ZipArchiveOutputStream(z.toFile())){
            var link=new ZipArchiveEntry("src/.git/objects");
            link.setUnixMode(0120777);
            out.putArchiveEntry(link);
            out.write("outside".getBytes());
            out.closeArchiveEntry();
        }
        assertThatThrownBy(()->extractor.extract(z,"link.zip",dir.resolve("out")))
                .isInstanceOf(SourceArchiveException.class)
                .extracting("code").isEqualTo(SourceArchiveErrorCode.SOURCE_ARCHIVE_UNSUPPORTED_STRUCTURE);
        assertThat(dir.resolve("out")).doesNotExist();
    }

    @Test void interruptedExtractionCleansPrivateTarget() throws Exception {
        Path z=dir.resolve("x.zip");
        try(var out=new ZipOutputStream(Files.newOutputStream(z))){
            out.putNextEntry(new ZipEntry("one"));out.write(97);out.closeEntry();
        }
        try {
            Thread.currentThread().interrupt();
            assertThatThrownBy(()->extractor.extract(z,"x.zip",dir.resolve("out"))).isInstanceOf(SourceArchiveException.class);
        } finally {Thread.interrupted();}
        assertThat(dir.resolve("out")).doesNotExist();
    }
}
