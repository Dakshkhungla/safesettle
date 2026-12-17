package dev.daksh.safesettle.repo;

import dev.daksh.safesettle.domain.Transfer;
import dev.daksh.safesettle.domain.TransferStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface TransferRepository extends JpaRepository<Transfer, UUID> {

    /**
     * A guarded transition. Returns 1 when the row moved, 0 when it was not in the expected
     * state, which the caller treats as a bug rather than ignoring.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            update transfers
               set status = :next,
                   settled_at = case when :next = 'SETTLED' then now() else settled_at end
             where id = :id
               and status = :expected
            """, nativeQuery = true)
    int transition(@Param("id") UUID id,
                   @Param("expected") String expected,
                   @Param("next") String next);

    List<Transfer> findByStatusIn(Collection<TransferStatus> statuses);
}
