package dev.daksh.safesettle.repo;

import dev.daksh.safesettle.domain.LedgerEntry;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, Long> {

    List<LedgerEntry> findByTransferIdOrderByIdAsc(UUID transferId);

    long countByTransferId(UUID transferId);
}
