package com.pm;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

/**
 * Runs every Flyway migration on an empty database, then lets Hibernate validate the result
 * against the entities. Fails when an entity changes without a matching migration (or vice versa).
 */
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
class SchemaMatchesEntitiesTest {

    @Test
    void migrationsProduceTheSchemaTheEntitiesExpect() {
        // Context startup (migrate + validate) is the assertion.
    }
}
