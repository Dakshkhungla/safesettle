package dev.daksh.safesettle.repo;

import dev.daksh.safesettle.domain.OutboxEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, Long> {

    @Query(value = """
            select * from outbox
             where published_at is null
             order by id
             limit :limit
             for update skip locked
            """, nativeQuery = true)
    List<OutboxEvent> lockUnpublishedBatch(@Param("limit") int limit);

    @Query(value = "select count(*) from outbox where published_at is null", nativeQuery = true)
    long countUnpublished();
}
