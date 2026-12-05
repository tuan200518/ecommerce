package com.shop.product;

import com.shop.product.config.SampleImageMigration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/** Ảnh picsum ngẫu nhiên của dữ liệu mẫu cũ được đổi sang ảnh minh họa; ảnh nhân viên tự đặt giữ nguyên. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:product-images;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "shop.flyway.clean-before-migrate=true", "spring.flyway.clean-disabled=false",
        "spring.kafka.listener.auto-startup=false",
        "shop.outbox.relay-enabled=false",
        "shop.kafka.create-topics=false",
        "shop.cache.enabled=false"
})
class SampleImageMigrationTest {

    @Autowired
    SampleImageMigration migration;
    @Autowired
    JdbcTemplate jdbc;

    private String image(String sku) {
        return jdbc.queryForObject("SELECT image_url FROM products WHERE sku = ?", String.class, sku);
    }

    @Test
    void oldRandomPicsumImages_areReplaced_customImagesAreKept() throws Exception {
        // Dữ liệu mẫu mới đã dùng ảnh minh họa
        assertThat(image("PHN-001")).isEqualTo("/products/PHN-001.svg");
        jdbc.update("UPDATE products SET image_url = 'https://picsum.photos/seed/PHN-001/600/400' WHERE sku = 'PHN-001'");
        jdbc.update("UPDATE products SET image_url = 'https://cdn.example/my-photo.jpg' WHERE sku = 'LAP-001'");
        // URL picsum mang SKU của sản phẩm KHÁC: không phải ảnh mẫu của chính nó → không đụng tới
        jdbc.update("UPDATE products SET image_url = 'https://picsum.photos/seed/PHN-002/600/400' WHERE sku = 'PHN-003'");

        migration.run(null);

        assertThat(image("PHN-001")).isEqualTo("/products/PHN-001.svg");
        assertThat(jdbc.queryForList("""
                SELECT i.url FROM product_images i JOIN products p ON p.id = i.product_id
                WHERE p.sku = 'PHN-001' ORDER BY i.sort_order""", String.class))
                .containsExactly("/products/PHN-001.svg", "/products/PHN-001-2.svg");
        assertThat(image("LAP-001")).isEqualTo("https://cdn.example/my-photo.jpg");
        assertThat(image("PHN-003")).isEqualTo("https://picsum.photos/seed/PHN-002/600/400");
    }
}
