package dev.pumpwatch.connectors.sec;

import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;

final class JdbcTickerStore implements TickerStore {
    private final JdbcTemplate jdbc;

    JdbcTickerStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<String> ticker(String cik) {
        return jdbc.queryForList("SELECT ticker FROM sec_company_tickers WHERE cik = ?", String.class, cik)
                .stream().findFirst();
    }

    /**
     * Upserts the mapping, then drops companies the new file no longer lists. A delisted CIK would otherwise keep its
     * old ticker, and once that symbol is reassigned its filings would be tagged with the new company. The prune is
     * skipped when the new file holds under half the stored rows, so a cut-short download cannot empty the mapping.
     */
    @Override
    public void saveAll(List<Entry> entries) {
        Integer stored = jdbc.queryForObject("SELECT count(*) FROM sec_company_tickers", Integer.class);
        var started = jdbc.queryForObject("SELECT now()", java.sql.Timestamp.class); // also safe inside a transaction
        jdbc.batchUpdate("""
                INSERT INTO sec_company_tickers (cik, ticker, title, updated_at) VALUES (?, ?, ?, now())
                ON CONFLICT (cik) DO UPDATE SET ticker = excluded.ticker, title = excluded.title, updated_at = now()
                """, entries, 1000, (ps, e) -> {
            ps.setString(1, e.cik());
            ps.setString(2, e.ticker());
            ps.setString(3, e.title());
        });
        if (stored != null && entries.size() * 2L >= stored)
            jdbc.update("DELETE FROM sec_company_tickers WHERE updated_at < ?", started);
    }
}
