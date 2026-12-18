package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.agent.Verification;
import dev.prreview.agent.Verification.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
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
    @Test void serverFiltersBeforePagingAndSeparatesVerificationDetails() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(get("/api/admin/reviews").param("keyword","21").param("size","1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].number").value(21));
        var records = new ArrayList<Verification>();
        for (int i = 1; i <= 12; i++) {
            var c = new Candidate("style","R4","P2","src/Foo.java",i,List.of(),"详细原因","待查看的证据");
            var a = new Attempt("建议",Check.FAIL,Check.PASS,Check.FAIL,"已遵守规范",null, Status.REJECTED);
            records.add(new Verification(c,List.of(a),Status.REJECTED,40,false));
        }
        var id = UUID.randomUUID().toString();
        var entry = new Archive.Record(id,"sample/other",99,"b".repeat(40),"SUCCESS","2026-12-01T00:00:00Z",
            300,12,0,"",List.of(),List.of(),Map.of(),List.of(),"GITHUB",null,"feature","main",records);
        archive.record(entry);
        archive.record(entry);
        mvc.perform(get("/api/admin/reviews").param("status","SUCCESS").param("keyword","FEATURE"))
            .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].id").value(id));
        mvc.perform(get("/api/admin/reviews/"+id)).andExpect(jsonPath("$.verifications[0]").doesNotExist());
        mvc.perform(get("/api/admin/verifications").param("reviewId",id).param("page","2").param("size","10"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(12))
            .andExpect(jsonPath("$.counts.REJECTED").value(12)).andExpect(jsonPath("$.items.length()").value(2))
            .andExpect(jsonPath("$.items[0].line").value(11)).andExpect(jsonPath("$.items[0].attempts").doesNotExist())
            .andExpect(jsonPath("$.items[0].evidence").doesNotExist());
        mvc.perform(get("/api/admin/verifications").param("status","CONFIRMED"))
            .andExpect(jsonPath("$.total").value(0)).andExpect(jsonPath("$.counts.REJECTED").value(12));
        mvc.perform(get("/api/admin/verifications").param("keyword","foo.JAVA").param("size","3"))
            .andExpect(jsonPath("$.total").value(12)).andExpect(jsonPath("$.items.length()").value(3));
        mvc.perform(get("/api/admin/verifications").param("reviewId",id).param("keyword","feature"))
            .andExpect(jsonPath("$.total").value(0)).andExpect(jsonPath("$.counts.REJECTED").doesNotExist());
        mvc.perform(get("/api/admin/verifications").param("reviewId",id).param("keyword","R4").param("page","2"))
            .andExpect(jsonPath("$.total").value(12)).andExpect(jsonPath("$.items.length()").value(2));
        mvc.perform(get("/api/admin/verifications").param("keyword","sample/other"))
            .andExpect(jsonPath("$.total").value(12));
        mvc.perform(get("/api/admin/reviews/"+id+"/verifications/10"))
            .andExpect(jsonPath("$.candidate.evidence").value("待查看的证据"))
            .andExpect(jsonPath("$.attempts[0].reason").value("已遵守规范"));
        mvc.perform(get("/api/admin/reviews/"+id+"/verifications/12")).andExpect(status().isNotFound());
        mvc.perform(get("/api/admin/verifications").param("page","0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/verifications").param("size","51")).andExpect(status().isBadRequest());
    }

    @Test void restartLoadsOldRecordsAndPruneRemovesExistingIndexRows() throws Exception {
        var first = items(controller.list(1,10)).get(0);
        var path = dir.resolve("reviews").resolve(first.get("id") + ".json");
        var mapper = new ObjectMapper();
        var old = mapper.readTree(path.toFile());
        ((com.fasterxml.jackson.databind.node.ObjectNode)old).remove("verifications");
        mapper.writeValue(path.toFile(),old);
        var restarted = new Archive(new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",dir.toString())),mapper);
        var view = new RecordController(restarted,null);
        assertThat(view.list(1,10)).containsEntry("total",23);
        assertThat(view.verifications(1,10,"ALL","",null)).containsEntry("total",0);
        java.nio.file.Files.setLastModifiedTime(path,java.nio.file.attribute.FileTime.from(Instant.EPOCH));
        restarted.prune(90);
        assertThat(view.list(1,10)).containsEntry("total",22);
        assertThat(items(view.list(1,10))).extracting(row -> row.get("id")).doesNotContain(first.get("id"));
    }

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
    @Test void listAndDetailExposeSourceAndTargetBranchesWhenPresent()throws Exception {
        String id=UUID.randomUUID().toString();
        archive.record(new Archive.Record(id,"owner/repo",99,"b".repeat(40),"SUCCESS",
            Instant.parse("2026-12-01T00:00:00Z").toString(),1200,2,0,"",List.of(),List.of(),
            Map.of(),List.of(),"GITHUB",null,"feature/login","main"));
        var first=items(controller.list(1,10)).get(0);
        assertThat(first).containsEntry("sourceBranch","feature/login").containsEntry("targetBranch","main");
        assertThat(items(controller.list(1,10)).get(1)).doesNotContainKeys("sourceBranch","targetBranch");
        var detail=controller.detail(id).getBody();
        assertThat(detail).isNotNull();
        assertThat(detail.sourceBranch()).isEqualTo("feature/login");
        assertThat(detail.targetBranch()).isEqualTo("main");
    }
    @Test void cancelledRecordsAreExcludedAndPrStateReflectsOpenAndClosed()throws Exception {
        String okId=UUID.randomUUID().toString();
        String cancelledId=UUID.randomUUID().toString();
        archive.record(new Archive.Record(okId,"owner/repo",108,"c".repeat(40),"SUCCESS",
            Instant.parse("2026-12-02T00:00:00Z").toString(),900,2,0,"",List.of(),List.of(),
            Map.of(),List.of(),"GITHUB",null,"feat/a","main"));
        archive.record(new Archive.Record(cancelledId,"owner/repo",108,"d".repeat(40),"CANCELLED",
            Instant.parse("2026-12-02T00:01:00Z").toString(),100,0,0,"PR 已关闭",List.of(),List.of(),
            Map.of(),List.of(),"GITHUB",null,"feat/a","main"));

        var allPage=controller.list(1,10,"ALL","108");
        assertThat(allPage).containsEntry("total",1);
        assertThat(items(allPage)).singleElement().satisfies(row->{
            assertThat(row).containsEntry("id",okId).containsEntry("prState","OPEN");
        });
        assertThat(controller.list(1,10,"CANCELLED","")).containsEntry("total",0);
        assertThat(controller.detail(okId).getBody().prState()).isEqualTo("OPEN");

        var pull=new Pull(dev.prreview.platform.Platform.GITHUB,"owner/repo",108,"d".repeat(40));
        archive.setPrState(pull,true);
        assertThat(items(controller.list(1,10,"ALL","108"))).singleElement().satisfies(row->
            assertThat(row).containsEntry("prState","CLOSED"));
        assertThat(controller.detail(okId).getBody().prState()).isEqualTo("CLOSED");

        archive.setPrState(pull,false);
        assertThat(items(controller.list(1,10,"ALL","108"))).singleElement().satisfies(row->
            assertThat(row).containsEntry("prState","OPEN"));
        assertThat(controller.detail(okId).getBody().prState()).isEqualTo("OPEN");
    }
}
