package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.SecretCipher;
import dev.prreview.notify.*;
import dev.prreview.storage.JsonStore;
import java.nio.file.*;
import java.io.*;
import java.util.*;

public final class OutcomeLedger {
    public record Entry(Pull pull,Archive.Session session,Archive.Record record,String notification,String subject,String text,String encryptedText) {}
    private final Path folder;
    private final SecretCipher cipher;
    private final JsonStore store;
    private final Archive archive;
    private final NotificationService notifications;
    private final ObjectMapper mapper;
    public OutcomeLedger(Path data,SecretCipher cipher,JsonStore store,Archive archive,NotificationService notifications,ObjectMapper mapper) {
        folder=data.resolve("outbox");this.cipher=cipher;this.store=store;this.archive=archive;this.notifications=notifications;this.mapper=mapper;
    }
    public void commit(Pull pull,Archive.Session session,Archive.Record record,NotificationSettings notification,String subject,String text)throws IOException {
        var entry=new Entry(pull,session,record,cipher.encrypt(mapper.writeValueAsString(notification),"notification:"+record.id()),subject,null,
            cipher.encrypt(text,"notification-text:"+record.id()));
        store.write(folder.resolve(record.id()+".json"),entry);
        deliver(entry);
    }
    public void recover()throws IOException {
        if(!Files.isDirectory(folder))return;
        List<Entry> entries=new ArrayList<>();
        try(var files=Files.newDirectoryStream(folder,"*.json")){for(Path path:files)store.read(path,Entry.class).ifPresent(entries::add);}
        entries.sort(Comparator.comparing(e->e.record().startedAt()));
        for(Entry entry:entries)deliver(entry);
    }
    private void deliver(Entry entry)throws IOException {
        var record=entry.record();
        if(entry.session()!=null) {
            var current=archive.load(entry.pull());
            current.published.putAll(entry.session().published);
            if(record.status().equals("SUCCESS")&&(current.completedAt==null||current.completedAt.compareTo(record.startedAt())<=0)) {
                current.head=entry.session().head;current.targetBranch=entry.session().targetBranch;
                current.summaryId=entry.session().summaryId;
                current.previousPr=entry.session().previousPr;current.lastSummary=entry.session().lastSummary;
                current.completedAt=record.startedAt();
            } else if(entry.session().summaryId!=null)current.summaryId=entry.session().summaryId;
            archive.save(entry.pull(),current);
        }
        archive.record(record);
        if(!record.status().equals("CANCELLED")) {
            var notification=mapper.readValue(cipher.decrypt(entry.notification(),"notification:"+record.id()),NotificationSettings.class);
            String text=entry.encryptedText()==null?entry.text():cipher.decrypt(entry.encryptedText(),"notification-text:"+record.id());
            try{notifications.send(notification,entry.subject(),text);}
            catch(NotificationException e) {
                archive.record(new Archive.Record(record.id(),record.repository(),record.number(),record.head(),record.status(),
                    record.startedAt(),record.durationMs(),record.modelCalls(),record.findingCount(),
                    (record.failure().isEmpty()?"":record.failure()+"；")+"通知未送达："+e.getMessage(),
                    record.findings(),record.discarded(),record.ruleStats(),record.subagents(),record.platform(),record.gitlabOrigin()));
            }
        }
        Files.deleteIfExists(folder.resolve(record.id()+".json"));
    }
}
