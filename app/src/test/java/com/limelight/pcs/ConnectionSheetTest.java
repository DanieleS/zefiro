package com.limelight.pcs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.ComputerDetails.AddressTuple;
import com.limelight.pcs.ConnectionSheet.Kind;
import com.limelight.pcs.ConnectionSheet.Row;

import org.junit.Test;

import java.util.List;

/**
 * The Connection sheet's rows and the route a host's pin and session line give polling.
 */
public class ConnectionSheetTest {

    private static final AddressTuple LAN = new AddressTuple("192.168.1.20", 47989);
    private static final AddressTuple VPN = new AddressTuple("host.vpn.example", 47989);
    private static final AddressTuple V6 = new AddressTuple("2001:db8::1", 47989);

    private static ComputerDetails host() {
        ComputerDetails details = new ComputerDetails();
        details.uuid = "uuid-1";
        details.name = "Taverna";
        details.localAddress = LAN;
        details.manualAddress = VPN;
        details.ipv6Address = V6;
        return details;
    }

    @Test
    public void automatic_isCheckedAndOffersEveryAddressToPin() {
        List<Row> rows = ConnectionSheet.rowsFor(host());

        assertEquals(4, rows.size());
        assertEquals(Kind.AUTOMATIC, rows.get(0).kind);
        assertTrue(rows.get(0).checked);
        for (Row row : rows.subList(1, rows.size())) {
            assertEquals(Kind.PIN, row.kind);
            assertFalse(row.checked);
        }
        assertNull(host().routeOverride());
    }

    @Test
    public void pinned_checksThePinAndOffersTheOthersJustOnce() {
        ComputerDetails details = host();
        details.preferredAddress = VPN;

        List<Row> rows = ConnectionSheet.rowsFor(details);

        assertEquals(6, rows.size());
        assertFalse(rows.get(0).checked);
        assertEquals(VPN, rows.get(2).address);
        assertTrue(rows.get(2).checked);
        assertEquals(Kind.ONCE, rows.get(4).kind);
        assertEquals(LAN, rows.get(4).address);
        assertEquals(Kind.ONCE, rows.get(5).kind);
        assertEquals(V6, rows.get(5).address);
    }

    @Test
    public void sessionLine_winsOverThePinWithoutReplacingIt() {
        ComputerDetails details = host();
        details.preferredAddress = VPN;
        details.sessionAddress = LAN;

        assertSame(LAN, details.routeOverride());
        assertEquals(VPN, details.preferredAddress);
        Row once = ConnectionSheet.rowsFor(details).get(4);
        assertEquals(Kind.ONCE, once.kind);
        assertEquals(LAN, once.address);
        assertTrue(once.checked);
    }

    @Test
    public void knownAddresses_keepsAPinThatIsNoLongerOneOfTheFour() {
        ComputerDetails details = host();
        AddressTuple old = new AddressTuple("10.0.0.9", 47989);
        details.preferredAddress = old;

        assertEquals(4, details.knownAddresses().size());
        assertTrue(details.knownAddresses().contains(old));
    }

    @Test
    public void update_keepsThePinWhenAPollResultHasNone() {
        ComputerDetails details = host();
        details.preferredAddress = VPN;

        ComputerDetails polled = new ComputerDetails();
        polled.uuid = "uuid-1";
        polled.name = "Taverna";
        details.update(polled);

        assertEquals(VPN, details.preferredAddress);
    }
}
