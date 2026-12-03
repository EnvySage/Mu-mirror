package org.xianshen.mumirrorb.tarot;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.xianshen.mumirrorb.grpc.gen.CommonProto;
import org.xianshen.mumirrorb.service.TarotChatContextService;
import org.xianshen.mumirrorb.service.TarotService;

import java.io.IOException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.xianshen.mumirrorb.tarot.TarotTypes.*;

class TarotChatContextServiceTest {
    private final UUID user = UUID.randomUUID();
    private final UUID session = UUID.randomUUID();
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final TarotService tarot = mock(TarotService.class);
    private final LocalDate today = LocalDate.of(2026, 12, 3);
    private final CommonProto.AssistantContext base = CommonProto.AssistantContext.getDefaultInstance();
    private TarotCatalog catalog;
    private TarotChatContextService service;

    @BeforeEach void setUp() throws IOException {
        catalog = new TarotCatalog(new ObjectMapper());
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any(TransactionDefinition.class))).thenAnswer(ignored -> new SimpleTransactionStatus());
        when(db.queryForObject(startsWith("SELECT EXISTS"), eq(Boolean.class), eq(session), eq(user))).thenReturn(true);
        state(Map.of());
        daily(null);
        service = new TarotChatContextService(db, tarot, catalog, manager);
    }

    @Test void exactPhraseUsesTheSavedCardWithTheCorrectOrientation() {
        var card = catalog.activeCards().get(0);
        var draw = dailyDraw("2026-12-03T16:36:19+08:00");
        daily(draw);

        var context = attach("我看占卜的运气也不怎么样，真倒霉").getDivination();
        assertEquals(draw.id().toString(), context.getDrawId());
        assertEquals(today.toString(), context.getDrawDate());
        assertEquals("explicit", context.getMentionMode());
        assertTrue(context.getEntertainmentOnly());
        assertEquals(card.name(), context.getCards(0).getCardName());
        assertEquals("reversed", context.getCards(0).getOrientation());
        assertEquals(card.reversedMeaning(), context.getCards(0).getInterpretation());
    }

    @Test void selectsTheNewestAvailableDrawUnlessTheUserNamesASpecificKind() {
        var draw = dailyDraw("2026-12-03T07:00:00+08:00");
        var reading = reading("2026-12-02T23:59:00Z");
        daily(draw);
        when(tarot.latestReading(user)).thenReturn(reading);

        assertEquals(reading.readingId().toString(), attach("今天真倒霉").getDivination().getDrawId());
        assertEquals(draw.id().toString(), attach("我的今日牌呢").getDivination().getDrawId());
        assertEquals(reading.readingId().toString(), attach("问一问抽到的牌呢").getDivination().getDrawId());

        daily(null);
        assertFalse(attach("我的日牌呢").hasDivination());
        assertEquals(reading.readingId().toString(), attach("有点焦虑").getDivination().getDrawId());
    }

    @Test void omitsMissingOrOldDrawsAndDoesNotReadAnotherUsersDraws() {
        assertFalse(attach("今天真倒霉").hasDivination());
        when(tarot.latestReading(user)).thenReturn(reading("2026-12-02T15:59:59Z"));
        assertFalse(attach("今天真倒霉").hasDivination());
        assertFalse(attach("我的问题牌呢").hasDivination());

        daily(dailyDraw("2026-12-03T07:00:00+08:00"));
        var stranger = UUID.randomUUID();
        assertFalse(service.attach(stranger, session, UUID.randomUUID(), "今天真倒霉", base, false).hasDivination());
        verify(tarot, never()).daily(stranger);
        verify(tarot, never()).latestReading(stranger);
    }

    @Test void casualOffersAreLimitedToOncePerDayAndCanBeSuppressed() {
        daily(dailyDraw("2026-12-03T07:00:00+08:00"));
        var firstRun = UUID.randomUUID();
        var offered = service.attach(user, session, firstRun, "今天真倒霉", base, false);
        assertEquals("casual", offered.getDivination().getMentionMode());
        verify(db).update(startsWith("UPDATE tarot_chat_state SET last_offered_date"),
                eq(today), eq(firstRun), eq(user), eq(session));
        state(Map.of("last_offered_date", today, "last_offered_run_id", firstRun));
        assertFalse(attach("我今天心情很差").hasDivination());
        assertTrue(attach("我的日牌呢").hasDivination());

        state(Map.of("suppressed", true));
        assertFalse(attach("有点焦虑").hasDivination());
    }

    private CommonProto.AssistantContext attach(String message) {
        return service.attach(user, session, UUID.randomUUID(), message, base, false);
    }

    private void state(Map<String, Object> values) {
        when(db.queryForMap(startsWith("SELECT * FROM tarot_chat_state"), eq(user), eq(session))).thenReturn(values);
    }

    private void daily(DailyDraw draw) {
        when(tarot.daily(user)).thenReturn(new DailyView(today, "Asia/Shanghai",
                OffsetDateTime.parse("2026-12-04T00:00:00+08:00"), draw, false, false));
    }

    private DailyDraw dailyDraw(String createdAt) {
        return new DailyDraw(UUID.randomUUID(), today, catalog.activeCards().get(0).id(), catalog.version(),
                OffsetDateTime.parse(createdAt), "reversed");
    }

    private ReadingView reading(String createdAt) {
        return new ReadingView(UUID.randomUUID(), catalog.activeCards().get(1).id(), catalog.version(),
                OffsetDateTime.parse(createdAt), UUID.randomUUID(), "upright");
    }
}
