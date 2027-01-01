// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;
import jakarta.persistence.*;
import lombok.Data;
import java.time.LocalDateTime;

@Entity
@Table(name="mobile_file_backup", uniqueConstraints=@UniqueConstraint(columnNames={"user_id","device_id","project_key","file_id"}))
@Data
public class MobileFileBackup {
    @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
    @Column(nullable=false) private Long userId;
    @Column(nullable=false,length=64) private String deviceId;
    @Column(nullable=false,length=64) private String projectKey;
    @Column(nullable=false,length=128) private String fileId;
    @Column(nullable=false,length=36) private String uid;
    @Column(nullable=false,length=512) private String name;
    @Column(nullable=false,length=1024) private String path;
    @Column(length=128) private String parentId;
    @Column(nullable=false,length=64) private String sha256;
    @Column(nullable=false) private Long size;
    @Column(nullable=false,length=1024) private String storagePath;
    @Column(nullable=false) private boolean pendingDeletion;
    @Column(nullable=false) private LocalDateTime updatedAt;
    /**
     * dev-board#3025: when a row marked {@code pendingDeletion} may be removed for good. {@link #PURGE_NOW} means at
     * once; any other time means the desktop reported a deleted file and the copy is held until then. Null on rows
     * marked before this column existed (or by an older server): the cleaner decides those once.
     */
    private LocalDateTime purgeAfter;
    /** dev-board#3025: set when support restores a held copy; until then a desktop delete for it is ignored. */
    private LocalDateTime keepUntil;
    /** dev-board#3198: when the desktop read this copy, or reported it deleted (milliseconds). Null from older desktops. */
    private Long sourceAt;

    public static final LocalDateTime PURGE_NOW=LocalDateTime.of(2000,1,1,0,0);
    /** Hidden from the owner, takes no space and is not metered, also while a late physical deletion is retried. */
    public boolean isHeld() { return pendingDeletion && purgeAfter!=null && !PURGE_NOW.equals(purgeAfter); }
    public void hold(LocalDateTime until) { pendingDeletion=true;purgeAfter=until;keepUntil=null; }
    /** A held copy that must go now stays outside usage, so it is not metered again for its last minute. */
    public void purgeNow() { purgeAfter=isHeld()?LocalDateTime.now():PURGE_NOW;pendingDeletion=true;keepUntil=null; }
}
