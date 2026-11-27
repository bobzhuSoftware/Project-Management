package com.pm.proxy;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SlugsTest {

    @Test
    void slugifyIsDnsSafe() {
        assertThat(Slugs.slugify("  Café Shop / Admin!! ")).isEqualTo("cafe-shop-admin");
        assertThat(Slugs.slugify("股票卡片")).isEmpty();
    }

    @Test
    void uniqueSlugAvoidsTakenNamesAndFallsBack() {
        assertThat(Slugs.uniqueSlug("Shop", "x", Set.of("shop", "shop-2"))).isEqualTo("shop-3");
        assertThat(Slugs.uniqueSlug("股票", "launch-1a2b", Set.of())).isEqualTo("launch-1a2b");
        assertThat(Slugs.uniqueSlug("股票", "测试", Set.of())).isEqualTo("app");
    }
}
