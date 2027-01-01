// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import java.io.*;
import java.time.Instant;
import java.util.List;

/** dev-board#3176: where the second copies are. Kept apart from {@link MobileRelayBlobStore}: nothing else in the app may reach them. */
public interface BackupCopyStore {
    record Copy(Long userId, String path, long size, Instant modifiedAt) {}

    /** Copies one original under the same name. Fails when a copy with that name is there already, or when the copy has another size. */
    void copy(Long userId, String path, long size);
    /** Every copy of one account. Fails when it cannot be read completely. */
    List<Copy> of(Long userId);
    List<Copy> all();
    void delete(Copy copy);
    InputStream open(Copy copy) throws IOException;
}
