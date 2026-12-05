package com.shop.product.config;

import com.shop.product.domain.Product;
import com.shop.product.domain.ProductRepository;
import com.shop.product.service.ProductService;
import com.shop.support.cluster.ClusterLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dữ liệu mẫu tạo trước phiên bản này dùng ảnh ngẫu nhiên của picsum.photos (không liên quan tới sản phẩm).
 * Khi khởi động, đổi các ảnh đó sang ảnh minh họa đúng sản phẩm. Chỉ đụng tới đúng dạng URL picsum do DataSeeder cũ
 * sinh ra – ảnh nhân viên tự đặt được giữ nguyên. Chạy lại vô hại (không còn URL picsum thì không làm gì).
 * <p>
 * Không cần phát sự kiện riêng: CatalogRepublisher phát lại toàn bộ danh mục khi ứng dụng sẵn sàng (sau bước này),
 * nên giỏ hàng, khuyến mãi, gợi ý... nhận ảnh mới qua product-events.
 */
@Component
@Order(100)
public class SampleImageMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SampleImageMigration.class);
    private static final Pattern PICSUM = Pattern.compile("^https://picsum\\.photos/seed/([A-Z]{3}-\\d{3})/600/400$");

    private final ProductRepository products;
    private final TransactionTemplate tx;
    private final ObjectProvider<CacheManager> caches;
    private final ClusterLock lock;

    public SampleImageMigration(ProductRepository products, TransactionTemplate tx, ObjectProvider<CacheManager> caches,
                                ClusterLock lock) {
        this.lock = lock;
        this.products = products;
        this.tx = tx;
        this.caches = caches;
    }

    @Override
    public void run(ApplicationArguments args) {
        // Nhiều bản sao khởi động cùng lúc: lần lượt từng bản sao; bản sao sau thấy dữ liệu đã có nên không tạo trùng
        lock.runExclusively("product-sample-images", Duration.ofMinutes(5), this::seed);
    }

    void seed() {
        Integer changed = tx.execute(status -> {
            int n = 0;
            for (Product p : products.findAll()) {
                Matcher m = p.getImageUrl() == null ? null : PICSUM.matcher(p.getImageUrl());
                if (m != null && m.matches() && m.group(1).equals(p.getSku())) {
                    p.update(p.getName(), p.getDescription(), p.getPrice(), p.getCategory(), DataSeeder.artUrl(p.getSku()));
                    p.replaceImages(DataSeeder.artGallery(p.getSku()));
                    n++;
                }
            }
            return n;
        });
        if (changed != null && changed > 0) {
            // Chi tiết sản phẩm được cache trong Redis (sống qua khởi động lại) → xóa để không trả ảnh cũ
            Optional.ofNullable(caches.getIfAvailable()).map(c -> c.getCache(ProductService.PRODUCT_CACHE))
                    .ifPresent(Cache::clear);
            log.info("Đã đổi ảnh ngẫu nhiên (picsum) của {} sản phẩm mẫu sang ảnh minh họa đúng sản phẩm", changed);
        }
    }
}
