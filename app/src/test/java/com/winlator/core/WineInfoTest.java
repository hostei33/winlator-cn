package com.winlator.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

// Goal: verify installed Wine folder names and "wine --version" output parse
// into the same prefix/version/subversion/arch the installer uses as identifiers.
public class WineInfoTest {
    @Test public void parsesNumericAndArchNames() {
        WineInfo info = WineInfo.fromIdentifier("wine-10.10-x86_64", "/wine");
        assertEquals("wine", info.prefix);
        assertEquals("10.10", info.version);
        assertNull(info.subversion);
        assertEquals("x86_64", info.arch);
        assertEquals("10.10-x86_64", info.fullVersion());
        assertEquals("wine-10.10-x86_64", info.identifier());
    }

    @Test public void acceptsAlphabeticSubversion() {
        WineInfo info = WineInfo.fromIdentifier("wine-10.10-custom", "/wine");
        assertEquals("wine", info.prefix);
        assertEquals("10.10", info.version);
        assertEquals("custom", info.subversion);
        assertNull(info.arch);
        assertEquals("wine-10.10-custom", info.identifier());

        WineInfo withArch = WineInfo.fromIdentifier("wine-10.10-staging-x86_64", "/wine");
        assertEquals("staging", withArch.subversion);
        assertEquals("x86_64", withArch.arch);
        assertEquals("wine-10.10-staging-x86_64", withArch.identifier());
    }

    @Test public void supportsProtonAndCaseInsensitiveNames() {
        WineInfo proton = WineInfo.fromIdentifier("proton-9.0-4", "/wine");
        assertEquals("proton", proton.prefix);
        assertEquals("9.0", proton.version);
        assertEquals("4", proton.subversion);

        WineInfo upper = WineInfo.fromIdentifier("WINE-10.10-CUSTOM", "/wine");
        assertEquals("10.10", upper.version);
        assertEquals("CUSTOM", upper.subversion);
    }

    @Test public void versionLineAllowsTrailingDistroSuffix() {
        WineInfo info = WineInfo.fromIdentifier("wine-10.10 (Ubuntu 10.10-1ubuntu1)", "/wine");
        assertEquals("wine", info.prefix);
        assertEquals("10.10", info.version);
        assertNull(info.subversion);

        WineInfo custom = WineInfo.fromIdentifier("wine-10.10-custom (test build)", "/wine");
        assertEquals("custom", custom.subversion);
    }

    @Test public void malformedIdentifierReturnsNull() {
        assertNull(WineInfo.fromIdentifier("not-a-wine", "/wine"));
        assertNull(WineInfo.fromIdentifier((String)null, "/wine"));
    }
}
