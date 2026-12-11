// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.ByteArrayResource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

/** GET /api/users/avatar/{filename} is anonymous: only generated avatar names may reach storage. */
@ExtendWith(MockitoExtension.class)
class UserControllerAvatarFilenameTest {

    @Mock
    private StorageServiceFactory storageServiceFactory;

    @Mock
    private StorageService storageService;

    @InjectMocks
    private UserController controller;

    @Test
    void generatedNamesAreServed() throws Exception {
        when(storageServiceFactory.getStorageService()).thenReturn(storageService);
        when(storageService.load(anyString())).thenReturn(new ByteArrayResource(new byte[] {1}));

        assertEquals(200, controller.getAvatar("42_1733800000000.png").getStatusCode().value());
        assertEquals(200, controller.getAvatar("42.jpeg").getStatusCode().value());
        verify(storageService).load("avatars/42_1733800000000.png");
        verify(storageService).load("avatars/42.jpeg");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "..\\projects\\5\\secret.png",
            "../projects/5/secret.png",
            "..\\root.png",
            "42_1.png\\..\\..\\x.png",
            "42_1.png.txt",
            "42_1.svg",
            "a_1.png",
            ".png",
    })
    void otherNamesNeverReachStorage(String filename) throws Exception {
        assertEquals(404, controller.getAvatar(filename).getStatusCode().value());
        verifyNoInteractions(storageServiceFactory);
    }
}
