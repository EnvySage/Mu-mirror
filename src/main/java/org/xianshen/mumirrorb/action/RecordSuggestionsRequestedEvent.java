package org.xianshen.mumirrorb.action;

import java.util.UUID;

public record RecordSuggestionsRequestedEvent(UUID userId, UUID actionId, int version) {}
