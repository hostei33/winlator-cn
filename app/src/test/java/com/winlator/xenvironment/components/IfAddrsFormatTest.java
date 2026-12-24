package com.winlator.xenvironment.components;

import com.winlator.core.NetworkHelper;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

// Goal: verify every ifaddrs line keeps netmask as the 6th comma-separated field so
// Wine's strtok(line, ",") never sees the trailing newline inside the netmask token.
// Method: format multiple entries (IPv4 before IPv6) and assert field count/token values.
public class IfAddrsFormatTest {
    @Test public void netmaskIsNeverTheLastFieldOnAnyLine() {
        NetworkHelper.IFAddress v4 = new NetworkHelper.IFAddress();
        v4.address = "10.94.66.89";
        v4.netmask = "255.255.255.252";
        NetworkHelper.IFAddress v6 = new NetworkHelper.IFAddress();
        v6.family = 10;
        v6.address = "2409:8a1e::1";
        v6.netmask = "ffff:ffff:ffff:ffff:0:0:0:0";

        String[] lines = NetworkInfoUpdateComponent
                .formatIFAddrsContent(Arrays.asList(v4, v6)).split("\n");
        assertEquals(2, lines.length);
        for (String line : lines) {
            String[] fields = line.split(",");
            assertEquals(7, fields.length);
            assertEquals("0", fields[6]);
            assertFalse(fields[5].contains("\n"));
        }
        assertEquals("255.255.255.252", lines[0].split(",")[5]);
        assertEquals("ffff:ffff:ffff:ffff:0:0:0:0", lines[1].split(",")[5]);
    }

    @Test public void emptyListStillWritesPlaceholderField() {
        String line = NetworkInfoUpdateComponent.formatIFAddrsContent(Collections.emptyList());
        assertEquals(7, line.split(",").length);
    }
}
