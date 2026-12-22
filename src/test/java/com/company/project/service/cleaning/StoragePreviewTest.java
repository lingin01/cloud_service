package com.company.project.service.cleaning;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
class StoragePreviewTest {
    @Test void neverDeletesAndExcludesUnconfirmedOrHeldFiles(@TempDir Path dir) throws Exception {
        var preview=new StoragePreview(null,new ObjectMapper(),dir.toString(),dir.toString());
        Files.writeString(dir.resolve("dispatch.json"),"{\"version\":1,\"delivered\":2}");
        for(int i=1;i<=3;i++) {
            var p=dir.resolve(String.format("%019d-%019d.json",i,i));
            Files.writeString(p,"abc");Files.setLastModifiedTime(p,FileTime.from(Instant.EPOCH));
            if(i==1) Files.createFile(dir.resolve(p.getFileName()+".keep"));
        }
        var c=preview.scan(dir,true,Instant.now());
        assertEquals(1,c.reviewFiles());assertEquals(3,c.reviewBytes());
        try(var files=Files.list(dir)){assertEquals(5,files.count());}
    }
}
