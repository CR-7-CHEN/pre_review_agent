package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class RecordPagingTest {
    @TempDir Path dir;
    Archive archive;
    RecordController controller;
    @BeforeEach void setup()throws Exception {
        var policy=new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",dir.toString()).withProperty("GITHUB_TOKEN","fixture")
            .withProperty("GITHUB_WEBHOOK_SECRET","fixture"));
        archive=new Archive(policy,new ObjectMapper());
        controller=new RecordController(archive,null);
        for(int i=0;i<23;i++)archive.record(new Archive.Record(UUID.randomUUID().toString(),"owner/repo",i,"a".repeat(40),"DONE",
            Instant.parse("2026-11-01T00:00:00Z").plusSeconds(i*60L).toString(),1000,1,0,null,List.of(),List.of()));
    }
    @SuppressWarnings("unchecked")
    static List<Map<String,Object>> items(Map<String,Object> page){return (List<Map<String,Object>>)page.get("items");}
    @Test void returnsRequestedPageNewestFirstWithTotal()throws Exception {
        var first=controller.list(1,10);
        assertThat(first).containsEntry("total",23).containsEntry("page",1).containsEntry("size",10);
        assertThat(items(first)).hasSize(10).extracting(r->r.get("number")).containsExactly(22,21,20,19,18,17,16,15,14,13);
        var last=controller.list(3,10);
        assertThat(items(last)).hasSize(3).extracting(r->r.get("number")).containsExactly(2,1,0);
    }
    @Test void pageBeyondTheEndIsEmptyButKeepsTotal()throws Exception {
        var beyond=controller.list(4,10);
        assertThat(items(beyond)).isEmpty();
        assertThat(beyond).containsEntry("total",23);
    }
    @Test void listItemsDoNotCarryFindingDetails()throws Exception {
        assertThat(items(controller.list(1,10)).get(0)).doesNotContainKeys("findings","discarded");
    }
    @Test void invalidPageOrSizeIsRejected() {
        assertThatThrownBy(()->controller.list(0,10)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->controller.list(1,0)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->controller.list(1,51)).isInstanceOf(ResponseStatusException.class);
    }
}
