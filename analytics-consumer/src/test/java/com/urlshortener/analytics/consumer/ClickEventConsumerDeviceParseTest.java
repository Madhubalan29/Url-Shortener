package com.urlshortener.analytics.consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("ClickEventConsumer#parseDeviceType — branch coverage")
class ClickEventConsumerDeviceParseTest {

    @Test
    @DisplayName("null / blank UA → unknown")
    void nullOrBlank() {
        assertEquals("unknown", ClickEventConsumer.parseDeviceType(null));
        assertEquals("unknown", ClickEventConsumer.parseDeviceType(""));
        assertEquals("unknown", ClickEventConsumer.parseDeviceType("  "));
    }

    @ParameterizedTest(name = "[{index}] {0} → {1}")
    @CsvSource(delimiter = '|', value = {
        // Bots first — Googlebot-Mobile contains "Mobile", the old code would have returned "mobile".
        "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)|bot",
        "Mozilla/5.0 (Linux; Android 6.0.1; Nexus 5X Build/MMB29P) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/41.0.2272.96 Mobile Safari/537.36 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)|bot",
        "Mozilla/5.0 (compatible; bingbot/2.0; +http://www.bing.com/bingbot.htm)|bot",
        "AhrefsBot/7.0 (+http://ahrefs.com/robot/)|bot",
        "Mozilla/5.0 (compatible; YandexBot/3.0; +http://yandex.com/bots)|bot",
        "Scrapy/2.6.1 (+https://scrapy.org) spider|bot",

        // Tablets — iPad never says "Mobile"; Android tablets drop "Mobile".
        "Mozilla/5.0 (iPad; CPU OS 13_2_3 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/13.0.3 Safari/605.1.15|tablet",
        "Mozilla/5.0 (Linux; Android 10; SM-T860) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/83.0.4103.106 Safari/537.36|tablet",
        "Some-UA (tablet)|tablet",

        // Mobile phones.
        "Mozilla/5.0 (iPhone; CPU iPhone OS 14_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/14.0 Mobile/15E148 Safari/604.1|mobile",
        "Mozilla/5.0 (Linux; Android 11; Pixel 5) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/90.0.4430.91 Mobile Safari/537.36|mobile",

        // Desktop fallback.
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36|desktop",
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36|desktop",
        "curl/8.1.2|desktop"
    })
    void branches(String ua, String expected) {
        assertEquals(expected, ClickEventConsumer.parseDeviceType(ua));
    }
}
