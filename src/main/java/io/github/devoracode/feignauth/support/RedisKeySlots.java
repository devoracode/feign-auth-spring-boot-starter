package io.github.devoracode.feignauth.support;

import org.springframework.data.redis.connection.ClusterSlotHashUtil;

import java.nio.charset.StandardCharsets;

/** 生成与已有缓存键同槽的 Redis Cluster 辅助键。 */
public final class RedisKeySlots {

    private RedisKeySlots() {
    }

    public static boolean sameSlot(String first, String second) {
        return slot(first) == slot(second);
    }

    public static String colocatedKey(String prefix, String namespace, String key, String tokenKey) {
        int open = tokenKey.indexOf('{');
        int close = open < 0 ? -1 : tokenKey.indexOf('}', open + 1);
        String tag;
        if (close > open + 1) {
            tag = tokenKey.substring(open + 1, close);
        }
        else if (tokenKey.indexOf('}') < 0) {
            tag = tokenKey;
        }
        else {
            tag = SlotTags.BY_SLOT[slot(tokenKey)];
        }
        if (open >= 0 && open < prefix.length() && (close <= open + 1 || close >= prefix.length())) {
            return "{" + tag + "}:" + prefix + namespace + key;
        }
        return prefix + namespace + "{" + tag + "}:" + key;
    }

    private static int slot(String key) {
        return ClusterSlotHashUtil.calculateSlot(key.getBytes(StandardCharsets.UTF_8));
    }

    /** 为无法直接用作 hash tag 的键，按 slot 选择一个只含数字的等价 tag。 */
    private static final class SlotTags {
        private static final String[] BY_SLOT = build();

        private static String[] build() {
            String[] tags = new String[16_384];
            int remaining = tags.length;
            for (int candidate = 0; remaining > 0; candidate++) {
                String tag = Integer.toString(candidate);
                int slot = slot(tag);
                if (tags[slot] == null) {
                    tags[slot] = tag;
                    remaining--;
                }
            }
            return tags;
        }
    }
}
