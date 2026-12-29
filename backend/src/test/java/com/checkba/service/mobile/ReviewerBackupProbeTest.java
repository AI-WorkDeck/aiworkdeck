// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.MobileFileBackup;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import java.time.LocalDateTime;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** dev-board#3025: the probes of the two independent reviews of #2847, test bodies unchanged. */
class ReviewerBackupProbeTest extends DesktopBackupFixture {
    @Autowired MobileRelayStoreService relay;
    private void restore(Desktop d) throws Exception {
        String admin = sessions.issue(users.findByUsername("admin").orElseThrow().getId());
        assertEquals(0, json("POST", "/api/admin/deleted-backups/restore", admin,
                Map.of("userId", d.userId)).path("code").asInt());
    }

    @Test void independentlyMeasuredMissingCases() throws Exception {
        for (int missing : List.of(1, 6, 12)) {
            Desktop d = new Desktop(12);
            Map<String,String> original = d.onPhone();
            var before = d.rows();
            for (int i=0; i<missing; i++) java.nio.file.Files.delete(d.home.resolve(d.tree.get(i).getFilePath()));
            d.lose(missing); d.minutes(4);
            long held = d.rows().stream().filter(MobileFileBackup::isHeld).count();
            long bytes = quota.usedBytes(d.userId), metered = quota.usedBytes(d.userId,true);
            System.out.printf("REVIEW missing=%d total=12 rows=%d held=%d listed=%d bytes=%d metered=%d retainedObjects=%d%n",
                    missing,d.rows().size(),held,d.onPhone().size(),bytes,metered,
                    before.stream().filter(DesktopBackupFixture::bytesExist).count());
            assertEquals(12,d.rows().size()); assertEquals(missing,held);
            assertEquals(12-missing,d.onPhone().size()); assertEquals(bytes(d.tree),bytes); assertEquals(bytes,metered);
            for (var row : d.rows()) if (row.isHeld()) {
                assertTrue(bytesExist(row));
                assertThrows(IllegalArgumentException.class, () -> service.content(d.userId,d.device,"42",row.getUid()));
                var denied=send("GET","/api/mobile/preview/catalog/"+d.project.getUid()+"/files/"+row.getUid()+"/content",d.session,null);
                assertNotEquals("application/octet-stream",denied.headers().firstValue("Content-Type").orElse(""));
            }
            assertFalse((Boolean)service.consent(d.userId).get("cleanupPending"));
            restore(d); d.minutes(2);
            assertEquals(original,d.onPhone());
        }
    }

    @Test void restoredFileReindexedWithSameUidMustReplaceOldBytes() throws Exception {
        Desktop d = new Desktop(1);
        var original = d.tree.get(0);
        d.lose(1); d.minutes(1); restore(d);
        d.add(99,original.getUid(),original.getName(),"new edited bytes after recovery");
        d.minutes(2);
        System.out.printf("REVIEW reindexed restore rows=%d visible=%s%n",d.rows().size(),d.onPhone());
        assertEquals(Map.of(original.getName(),"new edited bytes after recovery"),d.onPhone());
        assertEquals(1,d.rows().size(),"superseded recovered content must not remain billable");
    }

    @Test void restoredFileReindexedWithNewUidMustNotDuplicate() throws Exception {
        Desktop d = new Desktop(1);
        String name=d.tree.get(0).getName();
        d.lose(1); d.minutes(1); restore(d);
        d.add(99,UUID.randomUUID().toString(),name,"synthetic 1");
        d.minutes(2);
        System.out.printf("REVIEW reindexed new uid rows=%d active=%d used=%d%n",d.rows().size(),
                d.rows().stream().filter(r -> !r.isPendingDeletion()).count(),quota.usedBytes(d.userId));
        assertEquals(1,d.rows().size(),"restored and reuploaded identical content is one copy");
        assertEquals(Map.of(name,"synthetic 1"),d.onPhone());
    }

    @Test void legacyProjectDeletionMustNotBecomeThirtyDayRetention() throws Exception {
        Desktop d = new Desktop(1);
        relay.removeDirectoryEntry(d.userId,d.device,"42");
        // Old binary sets pendingDeletion only, leaving the two new nullable columns null.
        for (var r:d.rows()) { r.setPurgeAfter(null); r.setKeepUntil(null); backups.save(r); }
        d.tree.clear(); service.cleanDeleted();
        System.out.printf("REVIEW legacy deleted project rows=%d held=%d%n",d.rows().size(),
                d.rows().stream().filter(MobileFileBackup::isHeld).count());
        assertTrue(d.rows().isEmpty(),"a project already deleted before upgrade skips retention");
    }

    @Test void foreignAccountCannotReadRestoredBytes() throws Exception {
        Desktop owner = new Desktop(1), stranger = new Desktop(1);
        var file=owner.rows().get(0);
        owner.lose(1); owner.minutes(1); restore(owner);
        assertEquals(403,send("GET","/api/admin/deleted-backups?userId="+owner.userId,stranger.session,null).statusCode());
        assertEquals(403,send("GET","/api/admin/deleted-backups?userId="+owner.userId,"",null).statusCode());
        assertEquals(403,send("POST","/api/admin/deleted-backups/restore",stranger.session,Map.of("userId",owner.userId)).statusCode());
        assertThrows(IllegalArgumentException.class,()->service.content(stranger.userId,owner.device,"42",file.getUid()));
        var response=send("GET","/api/mobile/preview/catalog/"+owner.project.getUid()+"/files/"+file.getUid()+"/content",stranger.session,null);
        assertFalse(response.body().equals("synthetic 1"));
        assertEquals(Map.of("exhibit-1.pdf","synthetic 1"),owner.onPhone());
    }

    @Test void newUidAndChangedBytesMustConvergeAfterRecovery() throws Exception {
        Desktop d=new Desktop(1);
        d.lose(1);d.minutes(1);restore(d);
        d.add(99,UUID.randomUUID().toString(),"exhibit-1.pdf","changed new uid content");
        for(int round=1;round<=3;round++) {
            d.minutes(1);
            var state=deviceStates.findByUserIdAndDeviceId(d.userId,d.device).orElseThrow();
            state.setLastSeenAt(LocalDateTime.now().minusHours(1));deviceStates.save(state);
            var files=json("GET","/api/mobile/catalog/"+d.project.getUid()+"/files",d.session,null).path("files");
            List<String> contents=new ArrayList<>();
            for(var f:files) if("backup".equals(f.path("source").asText()))
                contents.add(send("GET","/api/mobile/preview/catalog/"+d.project.getUid()+"/files/"+f.path("uid").asText()+"/content",d.session,null).body());
            System.out.printf("R2 changedUid round=%d rows=%d used=%d expected=%d contents=%s%n",round,d.rows().size(),quota.usedBytes(d.userId,true),bytes(d.tree),contents);
        }
        assertEquals(bytes(d.tree),quota.usedBytes(d.userId,true),"old restored bytes must not stay billed");
    }
}
