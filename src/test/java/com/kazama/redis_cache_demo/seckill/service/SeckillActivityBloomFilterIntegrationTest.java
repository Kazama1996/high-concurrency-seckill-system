package com.kazama.redis_cache_demo.seckill.service;

import com.kazama.redis_cache_demo.AbstractIntegrationTest;
import com.kazama.redis_cache_demo.infra.bloomfilter.impl.ProductBloomFilterService;
import com.kazama.redis_cache_demo.infra.bloomfilter.impl.SeckillActivityBloomFilterService;
import com.kazama.redis_cache_demo.infra.vo.date.FutureDateRange;
import com.kazama.redis_cache_demo.product.entity.Product;
import com.kazama.redis_cache_demo.product.enums.ProductCategory;
import com.kazama.redis_cache_demo.product.repository.ProductRepository;
import com.kazama.redis_cache_demo.seckill.dto.CreateSeckillActivityRequest;
import com.kazama.redis_cache_demo.seckill.dto.SeckillActivityDTO;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.ZonedDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An activity created after startup must be found by rewarming. The activity Bloom filter is
 * loaded at startup, so before the after-commit listener it answered "does not exist" for such
 * an activity whenever it was missing from Redis, until the next restart.
 */
class SeckillActivityBloomFilterIntegrationTest extends AbstractIntegrationTest {

    @Autowired private SeckillActivityService seckillActivityService;
    @Autowired private SeckillActivityBloomFilterService seckillActivityBloomFilterService;
    @Autowired private ProductBloomFilterService productBloomFilterService;
    @Autowired private ProductRepository productRepository;

    private Product saveProduct() {
        Product product = new Product();
        product.setName("bloom-test");
        product.setCategory(ProductCategory.ELECTRONICS);
        product.setPrice(BigDecimal.valueOf(100));
        product.setStock(1_000);
        product.setIsSeckill(false);
        Product saved = productRepository.saveAndFlush(product);
        // Products are added to their filter only by DataInitService's rebuild, not on save
        productBloomFilterService.add(saved.getId());
        return saved;
    }

    private SeckillActivityDTO createActivity() {
        ZonedDateTime start = ZonedDateTime.now().plusDays(1);
        CreateSeckillActivityRequest request = new CreateSeckillActivityRequest(
                saveProduct().getId(), BigDecimal.valueOf(10), 10, 1,
                new FutureDateRange(start, start.plusHours(1)));
        return seckillActivityService.createActivities(List.of(request)).get(0);
    }

    @Test
    void createActivities_afterCommit_addsIdToFilter() {
        SeckillActivityDTO created = createActivity();

        assertThat(seckillActivityBloomFilterService.mightContain(created.id())).isTrue();
    }

    @Test
    void rewarming_activityCreatedAfterStartup_loadsFromDbInsteadOf404() {
        SeckillActivityDTO created = createActivity();

        SeckillActivityDTO rewarmed = seckillActivityService.rewarming(created.id());

        assertThat(rewarmed.id()).isEqualTo(created.id());
        assertThat(rewarmed.totalStock()).isEqualTo(10);
    }
}
