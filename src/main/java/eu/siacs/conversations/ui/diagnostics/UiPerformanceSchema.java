package eu.siacs.conversations.ui.diagnostics;

/** Closed event/source enums represented by inlined ints: no enum allocation on a disabled hook. */
public interface UiPerformanceSchema {
    int MESSAGE=0, MAM_PAGE=1, SCS_TEXT=2, MEDIA_METADATA=3, AUDIO_METADATA=4,
            TYPING=5, LIFECYCLE=6, PRIVACY=7, OTHER=8;
    int HEARTBEAT=0, FRAME=1, FRAME_OVERRUN=2, REFRESH_REQUEST=3, REFRESH_QUEUE=4,
            REFRESH_RUN=5, ACTIVITY_REFRESH=6, FRAGMENT_REFRESH=7, GATE_NONE=8,
            GATE_REBIND=9, GATE_REBUILD=10, GATE_DEFER=11, ADAPTER_NOTIFY=12,
            BIND_TEXT=13, BIND_MEDIA=14, BIND_AUDIO=15, BIND_ALBUM=16, BIND_STATUS=17,
            BIND_OTHER=18, POPULATE=19, OUTGOING_PREPARE=20, INCOMING_COALESCE=21,
            STATUS_DATES=22, MEDIA_GALLERY=23, CRYPTO_AVAILABLE=24, CRYPTO_MONITOR_WAIT=25,
            CRYPTO_MONITOR_HOLD=26, ACTIVATION_READ=27, JOURNAL_DECRYPT=28,
            DRAFT_LOAD=29, DRAFT_SAVE=30, VAULT_READ=31, VAULT_WRITE=32, OMEMO_BANNER=33,
            HAS_VERIFIED=34, TRUST_SQL=35, TOOLBAR_BITMAP=36, AVATAR_CACHE_HIT=37,
            AVATAR_CACHE_MISS=38, AVATAR_DECODE=39, TOOLBAR_COMPOSITE=40, MEDIA_REQUEST=41,
            MEDIA_QUEUE=42, MEDIA_WORK=43, MEDIA_COMPLETION=44, MEDIA_NOTIFY=45,
            AUDIO_REQUEST=46, AUDIO_QUEUE=47, AUDIO_WORK=48, AUDIO_COMPLETION=49, AUDIO_NOTIFY=50,
            REACTION_PERSIST=51, MESSAGES_WAIT=52, MESSAGES_HOLD=53, CONVERSATIONS_WAIT=54,
            CONVERSATIONS_HOLD=55, MAM_READY=56, MAM_CALLBACK_QUEUE=57, MAM_PUBLICATION=58,
            MAM_TERMINAL_RELEASE=59, MAM_CALLBACK_ENQUEUE=60, MAM_STALE=61, LIFECYCLE_EVENT=62,
            OTHER_OPERATION=63, REFRESH_POST_IMMEDIATE=64, REFRESH_POST_DELAYED=65,
            REFRESH_INLINE=66, QUEUE_STAMP_REPLACED=67, MAM_UI_DEFER=68, MESSAGE_SQL_UPDATE=69, FRAGMENT_REFRESH_BODY=70, MESSAGE_LINK_WAIT=71, MESSAGE_LINK_HOLD=72,
            OMEMO_UI_REQUEST=73, OMEMO_UI_CACHE_HIT=74, OMEMO_UI_COALESCED=75, OMEMO_UI_WORK=76,
            OMEMO_UI_QUEUE=77, OMEMO_UI_PUBLISH=78, OMEMO_UI_STALE=79, OMEMO_UI_ERROR=80,
            DB_READABLE=81, DB_WRITABLE=82, TRUST_QUERY=83, TRUST_CURSOR_COUNT=84, TRUST_CURSOR_MOVE=85, TRUST_RESULT_DECODE=86, TRUST_CURSOR_CLOSE=87, TRUST_UPDATE=88, DB_TX_BEGIN=89, DB_TX_BODY=90, DB_TX_END=91, FRAGMENT_LIST_WAIT=92, FRAGMENT_LIST_HOLD=93, DYNAMIC_SIGNATURE=94, TIMELINE_GATE=95, TIMELINE_POLICY=96, TIMELINE_REBUILD=97, COMPOSER_STATE=98, CHAT_HINT=99, SEND_BUTTON=100, EDITABILITY=101, REFRESH_SESSIONS=102, MUC_SUBJECT=103, CHROME_LAYOUT=104, REFRESH_PREFLIGHT=105, ACTIVITY_MENU=106, ACTIVITY_FRAGMENTS=107, ACTIVITY_TITLE=108, FRAGMENT_START=109, FRAGMENT_STOP=110, MAM_SQL_WRITE=111,
            ATTRIBUTES_WAIT=112, ATTRIBUTES_HOLD=113, ATTRIBUTES_SERIALIZE=114, ATTRIBUTES_SNAPSHOT_PUBLISH=115, CORRECTING_MESSAGE_LOOKUP=116,
            CONTACT_OMEMO_REQUEST=117, CONTACT_OMEMO_WORK=118, CONTACT_OMEMO_PUBLISH=119,
            ATTRIBUTES_PERSIST_WAIT=120, ATTRIBUTES_PERSIST_HOLD=121;

    static String sourceName(int kind) {
        switch (kind) {
            case MESSAGE:return "MESSAGE"; case MAM_PAGE:return "MAM_PAGE";
            case SCS_TEXT:return "SCS_TEXT"; case MEDIA_METADATA:return "MEDIA_METADATA";
            case AUDIO_METADATA:return "AUDIO_METADATA"; case TYPING:return "TYPING";
            case LIFECYCLE:return "LIFECYCLE"; case PRIVACY:return "PRIVACY"; default:return "OTHER";
        }
    }
    static String name(int kind) {
        switch (kind) {
            case ATTRIBUTES_PERSIST_WAIT:return "ATTRIBUTES_PERSIST_WAIT";
            case ATTRIBUTES_PERSIST_HOLD:return "ATTRIBUTES_PERSIST_HOLD";
            case ATTRIBUTES_WAIT:return "ATTRIBUTES_WAIT";
            case ATTRIBUTES_HOLD:return "ATTRIBUTES_HOLD";
            case ATTRIBUTES_SERIALIZE:return "ATTRIBUTES_SERIALIZE";
            case ATTRIBUTES_SNAPSHOT_PUBLISH:return "ATTRIBUTES_SNAPSHOT_PUBLISH";
            case CONTACT_OMEMO_REQUEST:return "CONTACT_OMEMO_REQUEST";
            case CONTACT_OMEMO_WORK:return "CONTACT_OMEMO_WORK";
            case CONTACT_OMEMO_PUBLISH:return "CONTACT_OMEMO_PUBLISH";
            case CORRECTING_MESSAGE_LOOKUP:return "CORRECTING_MESSAGE_LOOKUP";
            case MAM_SQL_WRITE:return "MAM_SQL_WRITE";
            case DB_READABLE:return "DB_READABLE";
            case DB_WRITABLE:return "DB_WRITABLE";
            case TRUST_QUERY:return "TRUST_QUERY";
            case TRUST_CURSOR_COUNT:return "TRUST_CURSOR_COUNT";
            case TRUST_CURSOR_MOVE:return "TRUST_CURSOR_MOVE";
            case TRUST_RESULT_DECODE:return "TRUST_RESULT_DECODE";
            case TRUST_CURSOR_CLOSE:return "TRUST_CURSOR_CLOSE";
            case TRUST_UPDATE:return "TRUST_UPDATE";
            case DB_TX_BEGIN:return "DB_TX_BEGIN";
            case DB_TX_BODY:return "DB_TX_BODY";
            case DB_TX_END:return "DB_TX_END";
            case FRAGMENT_LIST_WAIT:return "FRAGMENT_LIST_WAIT";
            case FRAGMENT_LIST_HOLD:return "FRAGMENT_LIST_HOLD";
            case DYNAMIC_SIGNATURE:return "DYNAMIC_SIGNATURE";
            case TIMELINE_GATE:return "TIMELINE_GATE";
            case TIMELINE_POLICY:return "TIMELINE_POLICY";
            case TIMELINE_REBUILD:return "TIMELINE_REBUILD";
            case COMPOSER_STATE:return "COMPOSER_STATE";
            case CHAT_HINT:return "CHAT_HINT";
            case SEND_BUTTON:return "SEND_BUTTON";
            case EDITABILITY:return "EDITABILITY";
            case REFRESH_SESSIONS:return "REFRESH_SESSIONS";
            case MUC_SUBJECT:return "MUC_SUBJECT";
            case CHROME_LAYOUT:return "CHROME_LAYOUT";
            case REFRESH_PREFLIGHT:return "REFRESH_PREFLIGHT";
            case ACTIVITY_MENU:return "ACTIVITY_MENU";
            case ACTIVITY_FRAGMENTS:return "ACTIVITY_FRAGMENTS";
            case ACTIVITY_TITLE:return "ACTIVITY_TITLE";
            case FRAGMENT_START:return "FRAGMENT_START";
            case FRAGMENT_STOP:return "FRAGMENT_STOP";
            case OMEMO_UI_REQUEST:return "OMEMO_UI_REQUEST"; case OMEMO_UI_CACHE_HIT:return "OMEMO_UI_CACHE_HIT";
            case OMEMO_UI_COALESCED:return "OMEMO_UI_COALESCED"; case OMEMO_UI_WORK:return "OMEMO_UI_WORK";
            case OMEMO_UI_QUEUE:return "OMEMO_UI_QUEUE"; case OMEMO_UI_PUBLISH:return "OMEMO_UI_PUBLISH";
            case OMEMO_UI_STALE:return "OMEMO_UI_STALE"; case OMEMO_UI_ERROR:return "OMEMO_UI_ERROR";

            case MESSAGE_LINK_WAIT:return "MESSAGE_LINK_WAIT_SAMPLED";
            case MESSAGE_LINK_HOLD:return "MESSAGE_LINK_HOLD_SAMPLED";
            case FRAGMENT_REFRESH_BODY:return "FRAGMENT_REFRESH_BODY";
            case MESSAGE_SQL_UPDATE:return "MESSAGE_SQL_UPDATE";
            case MAM_UI_DEFER:return "MAM_UI_READY_TO_PUBLISH";
            case REFRESH_POST_IMMEDIATE:return "REFRESH_POST_IMMEDIATE"; case REFRESH_POST_DELAYED:return "REFRESH_POST_DELAYED";
            case REFRESH_INLINE:return "REFRESH_INLINE"; case QUEUE_STAMP_REPLACED:return "QUEUE_STAMP_REPLACED";
            case HEARTBEAT:return "HEARTBEAT"; case FRAME:return "FRAME_NON_FIRST"; case FRAME_OVERRUN:return "FRAME_OVERRUN";
            case REFRESH_REQUEST:return "REFRESH_REQUEST"; case REFRESH_QUEUE:return "REFRESH_LATEST_REQUEST_TO_RUN";
            case REFRESH_RUN:return "REFRESH_RUN"; case ACTIVITY_REFRESH:return "ACTIVITY_REFRESH";
            case FRAGMENT_REFRESH:return "FRAGMENT_REFRESH"; case GATE_NONE:return "NONE"; case GATE_REBIND:return "REBIND";
            case GATE_REBUILD:return "REBUILD"; case GATE_DEFER:return "DEFER"; case ADAPTER_NOTIFY:return "ADAPTER_NOTIFY";
            case BIND_TEXT:return "BIND_TEXT"; case BIND_MEDIA:return "BIND_MEDIA"; case BIND_AUDIO:return "BIND_AUDIO";
            case BIND_ALBUM:return "BIND_ALBUM"; case BIND_STATUS:return "BIND_STATUS"; case BIND_OTHER:return "BIND_OTHER";
            case POPULATE:return "POPULATE"; case OUTGOING_PREPARE:return "OUTGOING_PREPARE";
            case INCOMING_COALESCE:return "INCOMING_COALESCE"; case STATUS_DATES:return "STATUS_DATES";
            case MEDIA_GALLERY:return "MEDIA_GALLERY"; case CRYPTO_AVAILABLE:return "CRYPTO_AVAILABLE";
            case CRYPTO_MONITOR_WAIT:return "CRYPTO_MONITOR_WAIT"; case CRYPTO_MONITOR_HOLD:return "CRYPTO_MONITOR_HOLD";
            case ACTIVATION_READ:return "ACTIVATION_READ"; case JOURNAL_DECRYPT:return "JOURNAL_DECRYPT";
            case DRAFT_LOAD:return "DRAFT_LOAD"; case DRAFT_SAVE:return "DRAFT_SAVE";
            case VAULT_READ:return "VAULT_READ"; case VAULT_WRITE:return "VAULT_WRITE";
            case OMEMO_BANNER:return "OMEMO_BANNER"; case HAS_VERIFIED:return "HAS_VERIFIED_FINGERPRINT"; case TRUST_SQL:return "TRUST_SQL";
            case TOOLBAR_BITMAP:return "TOOLBAR_BITMAP"; case AVATAR_CACHE_HIT:return "AVATAR_CACHE_HIT";
            case AVATAR_CACHE_MISS:return "AVATAR_CACHE_MISS"; case AVATAR_DECODE:return "AVATAR_DECODE";
            case TOOLBAR_COMPOSITE:return "TOOLBAR_COMPOSITE"; case MEDIA_REQUEST:return "MEDIA_REQUEST";
            case MEDIA_QUEUE:return "MEDIA_QUEUE"; case MEDIA_WORK:return "MEDIA_WORK";
            case MEDIA_COMPLETION:return "MEDIA_COMPLETION"; case MEDIA_NOTIFY:return "MEDIA_NOTIFY";
            case AUDIO_REQUEST:return "AUDIO_REQUEST"; case AUDIO_QUEUE:return "AUDIO_QUEUE"; case AUDIO_WORK:return "AUDIO_WORK";
            case AUDIO_COMPLETION:return "AUDIO_COMPLETION"; case AUDIO_NOTIFY:return "AUDIO_NOTIFY";
            case REACTION_PERSIST:return "REACTION_ACTION_WITH_REFRESH"; case MESSAGES_WAIT:return "MESSAGES_WAIT";
            case MESSAGES_HOLD:return "MESSAGES_HOLD"; case CONVERSATIONS_WAIT:return "CONVERSATIONS_WAIT";
            case CONVERSATIONS_HOLD:return "CONVERSATIONS_HOLD"; case MAM_READY:return "MAM_DURABLE_PAGE_READY";
            case MAM_CALLBACK_QUEUE:return "MAM_CALLBACK_QUEUE"; case MAM_PUBLICATION:return "MAM_PUBLICATION";
            case MAM_TERMINAL_RELEASE:return "MAM_TERMINAL_RELEASE"; case MAM_CALLBACK_ENQUEUE:return "MAM_CALLBACK_ENQUEUE";
            case MAM_STALE:return "MAM_STALE"; case LIFECYCLE_EVENT:return "LIFECYCLE"; default:return "OTHER_OPERATION";
        }
    }
    static String groupName(int group) {
        switch (group) {
            case 0:return "Main / Frame Samples"; case 1:return "Refresh Pipeline Samples"; case 2:return "Timeline Preparation";
            case 3:return "Message Bind"; case 4:return "SCS / Keystore"; case 5:return "SQLite / OMEMO";
            case 6:return "Lock Contention"; case 7:return "Worker Queues"; default:return "MAM Publication";
        }
    }
    static int group(int kind) {
        if (kind == ATTRIBUTES_PERSIST_WAIT || kind == ATTRIBUTES_PERSIST_HOLD) return 6;
        if (kind >= ATTRIBUTES_WAIT && kind <= CORRECTING_MESSAGE_LOOKUP) return 6;
        if (kind == MAM_SQL_WRITE) return 5;
        if (kind >= DB_READABLE && kind <= DB_TX_END) return 5;
        if (kind >= FRAGMENT_LIST_WAIT && kind <= FRAGMENT_STOP) return 1;
        if (kind >= CONTACT_OMEMO_REQUEST && kind <= CONTACT_OMEMO_PUBLISH) return 5;
        if (kind >= OMEMO_UI_REQUEST && kind <= OMEMO_UI_ERROR) return 5;
        if (kind <= FRAME_OVERRUN) return 0;
        if (kind <= ADAPTER_NOTIFY || kind == LIFECYCLE_EVENT || kind == FRAGMENT_REFRESH_BODY || (kind >= REFRESH_POST_IMMEDIATE && kind <= QUEUE_STAMP_REPLACED)) return 1;
        if (kind <= BIND_OTHER) return 3;
        if (kind <= MEDIA_GALLERY) return 2;
        if (kind == MESSAGE_LINK_WAIT || kind == MESSAGE_LINK_HOLD || kind == CRYPTO_MONITOR_WAIT || kind == CRYPTO_MONITOR_HOLD || (kind >= MESSAGES_WAIT && kind <= CONVERSATIONS_HOLD)) return 6;
        if (kind >= OMEMO_BANNER && kind <= TRUST_SQL || kind == REACTION_PERSIST || kind == MESSAGE_SQL_UPDATE) return 5;
        if (kind >= MEDIA_REQUEST && kind <= AUDIO_NOTIFY) return 7;
        if (kind >= MAM_READY && kind <= MAM_STALE || kind == MAM_UI_DEFER) return 8;
        return 4;
    }
}
