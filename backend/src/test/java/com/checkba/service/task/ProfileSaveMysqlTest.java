// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.task;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.TestPropertySource;

/** {@link ProfileSaveDatabaseTest} 的全部用例跑在 MySQL 8 上。默认不跑，开关与服务器的约定同 ProjectProfileFieldMysqlSchemaTest；另用一个库，本类真提交、不回滚。 */
@EnabledIfEnvironmentVariable(named = "AWD_MYSQL_SCHEMA_CHECK", matches = "1")
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:13306/checkba_profile_save?createDatabaseIfNotExist=true&useUnicode=true&characterEncoding=utf-8&useSSL=false&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true",
        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
        "spring.datasource.username=root",
        "spring.datasource.password=checkba123",
        "spring.jpa.database-platform=org.hibernate.dialect.MySQL8Dialect"
})
class ProfileSaveMysqlTest extends ProfileSaveDatabaseTest {
}
