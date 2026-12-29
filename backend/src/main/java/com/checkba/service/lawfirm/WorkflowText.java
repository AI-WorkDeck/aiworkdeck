// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.lawfirm;

import com.checkba.service.LangText;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;

/** Localized workflow recovery messages; shared wording lives in the resource catalogue. */
final class WorkflowText {
    private WorkflowText() {}
    private static final Map<String,Map<String,String>> MESSAGES=load();
    private static Map<String,Map<String,String>> load() {
        try(var input=WorkflowText.class.getResourceAsStream("/i18n/lawfirm-workflow.json")) {
            if(input==null) throw new IllegalStateException("Workflow messages missing");
            return new ObjectMapper().readValue(input,new TypeReference<>(){});
        } catch(java.io.IOException failure) {throw new ExceptionInInitializerError(failure);}
    }
    static String get(String key) {
        var values=MESSAGES.get(key);
        if(values==null) throw new IllegalArgumentException("Unknown workflow message token: "+key);
        return LangText.of(values);
    }
}
