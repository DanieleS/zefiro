package com.limelight.pcs;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;

import com.limelight.R;
import com.limelight.companion.CompanionDisplayManager;
import com.limelight.main.WindowClass;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.ComputerDetails.AddressTuple;
import com.limelight.ui.MenuSheet;

import java.util.ArrayList;
import java.util.List;

/**
 * The "Connection" sheet of a host: which of its addresses (LAN, IPv6, VPN or remote) to use.
 *
 * <pre>
 *   Automatic            the default: whichever address answers, as polling always did
 *   &lt;address&gt; ...       pin that address: it is the only one tried, and the choice is saved
 *   Just this time: ...  with a pin, another address for this run only; the pin stays saved
 * </pre>
 *
 * The rows are decided by {@link #rowsFor}, a pure function of the host, so they can be tested
 * without a screen. Main thread only.
 */
public final class ConnectionSheet {

    /** What a row does. */
    public enum Kind {
        /** Back to automatic switching. */
        AUTOMATIC,
        /** Save this address as the only one to use. */
        PIN,
        /** Use this address for this run only. */
        ONCE
    }

    /** One row: what it does, and the address it names (null for automatic). */
    public static final class Row {
        @NonNull
        public final Kind kind;
        @Nullable
        public final AddressTuple address;
        /** Whether this is what the host uses now. */
        public final boolean checked;

        Row(@NonNull Kind kind, @Nullable AddressTuple address, boolean checked) {
            this.kind = kind;
            this.address = address;
            this.checked = checked;
        }
    }

    /** What a choice asks the service to do. */
    public interface Chooser {
        void choose(@NonNull Kind kind, @Nullable AddressTuple address);
    }

    private ConnectionSheet() {
    }

    /**
     * The rows for a host: Automatic, then a pin row for every known address, then, when an
     * address is pinned, a once row for each of the others. The checked row is the pinned one,
     * or Automatic without a pin; an address picked for this run is checked in its once row.
     */
    @NonNull
    public static List<Row> rowsFor(@NonNull ComputerDetails details) {
        List<Row> rows = new ArrayList<>();
        List<AddressTuple> known = details.knownAddresses();
        rows.add(new Row(Kind.AUTOMATIC, null, details.preferredAddress == null));
        for (AddressTuple address : known) {
            rows.add(new Row(Kind.PIN, address, address.equals(details.preferredAddress)));
        }
        if (details.preferredAddress != null) {
            for (AddressTuple address : known) {
                if (!address.equals(details.preferredAddress)) {
                    rows.add(new Row(Kind.ONCE, address, address.equals(details.sessionAddress)));
                }
            }
        }
        return rows;
    }

    /** What kind of line an address is for this host, as a label. */
    @StringRes
    static int kindLabel(@NonNull ComputerDetails details, @NonNull AddressTuple address) {
        if (address.equals(details.localAddress)) {
            return R.string.connection_kind_lan;
        }
        if (address.equals(details.manualAddress)) {
            return R.string.connection_kind_manual;
        }
        if (address.equals(details.remoteAddress)) {
            return R.string.connection_kind_remote;
        }
        if (address.equals(details.ipv6Address)) {
            return R.string.connection_kind_ipv6;
        }
        return R.string.connection_kind_other;
    }

    /** Builds the sheet for a host; each row calls {@code chooser}. */
    @NonNull
    public static MenuSheet build(@NonNull Context context, @NonNull ComputerDetails details,
                                  @NonNull Chooser chooser) {
        MenuSheet sheet = new MenuSheet(context)
                .setTitle(context.getString(R.string.pcview_menu_connection))
                .setSubtitle(details.name)
                .setColumnsWhenShort(true);
        for (final Row row : rowsFor(details)) {
            Runnable action = () -> chooser.choose(row.kind, row.address);
            if (row.kind == Kind.AUTOMATIC) {
                sheet.addChecked(context.getString(R.string.connection_automatic), row.checked,
                        action);
                continue;
            }
            String line = context.getString(kindLabel(details, row.address))
                    + " · " + HostStatus.addressText(row.address);
            if (row.kind == Kind.ONCE) {
                line = context.getString(R.string.connection_once_format, line);
            }
            sheet.addChecked(line, row.checked, action);
        }
        return sheet;
    }

    /** Shows the sheet where the host actions' sheet would: a bottom sheet, or centred for the d-pad. */
    public static void show(@NonNull Context context, @NonNull ComputerDetails details,
                            @NonNull Chooser chooser) {
        MenuSheet sheet = build(context, details, chooser);
        boolean compact = WindowClass.from(context.getResources().getConfiguration().screenWidthDp)
                == WindowClass.COMPACT;
        if (compact || !CompanionDisplayManager.isShowing()) {
            sheet.showBottom(context);
        } else {
            sheet.showCentered(context);
        }
    }
}
