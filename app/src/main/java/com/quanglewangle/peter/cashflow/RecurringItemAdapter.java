package com.quanglewangle.peter.cashflow;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.quanglewangle.peter.cashflow.data.CardPurchase;
import com.quanglewangle.peter.cashflow.data.CreditCardEntity;
import com.quanglewangle.peter.cashflow.data.EntryEntity;
import com.quanglewangle.peter.cashflow.data.RecurringItemEntity;

import java.text.DateFormatSymbols;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

public class RecurringItemAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

    public interface OnItemClick {
        void onClick(RecurringItemEntity item);
    }

    public interface OnTodayClick {
        void onTodayClick(int day, double balance);
    }

    public interface OnCardPurchaseClick {
        void onClick(CardPurchase purchase);
    }

    public interface OnEntryClick {
        void onClick(EntryEntity entry);
    }

    public interface OnCardItemLongClick {
        void onLongClick(RecurringItemEntity item, int payYear, int payMonth);
    }

    private static final int TYPE_ITEM          = 0;
    private static final int TYPE_TODAY         = 1;
    private static final int TYPE_CARD_PURCHASE = 2;
    private static final int TYPE_CHECKPOINT    = 3;

    private static class TodayMarker {
        final int day;
        final double balance;
        TodayMarker(int day, double balance) { this.day = day; this.balance = balance; }
    }

    private static class CheckpointMarker {
        final int day;
        final double balance;
        CheckpointMarker(int day, double balance) { this.day = day; this.balance = balance; }
    }

    /** One real occurrence of a recurring item for the displayed month -- a
     *  four_weekly item can have more than one (28-day drift against the
     *  calendar), each with its own day/amount/status, so a distinct instance
     *  is needed per occurrence rather than one shared row per template. */
    private static class RecurringOccurrence {
        final RecurringItemEntity item;
        final EntryEntity entry;
        RecurringOccurrence(RecurringItemEntity item, EntryEntity entry) { this.item = item; this.entry = entry; }
    }

    private List<RecurringItemEntity> items = new ArrayList<>();
    private List<EntryEntity> oneOffEntries = new ArrayList<>();
    private List<CardPurchase> cardPurchases = new ArrayList<>();
    // Maps recurringItemId → every real entry generated for it this displayed
    // month (usually one, but a four_weekly item can have two -- see
    // RecurringOccurrence). Entries can differ from the template (a different
    // due_day after a template edit, or item_type changed since generation),
    // so occurrence rows always read from the entry itself, never the template,
    // for anything that affects balance/positioning -- matches what the server
    // actually summed when it computed periodNet/carried-forward.
    private java.util.Map<Long, List<EntryEntity>> entriesByItemId = new java.util.HashMap<>();

    // sortedContentRows = RecurringItemEntity | EntryEntity, sorted by day
    private List<Object> sortedContentRows = new ArrayList<>();
    private double[] runningBalances = new double[0]; // parallel to sortedContentRows
    private List<Object> displayRows = new ArrayList<>(); // sortedContentRows + TodayMarker

    // Checkpoint: most recent balance snapshot at or before the displayed month
    private int checkpointYear = 0;
    private int checkpointMonth = 0;
    private int checkpointDay = 0;
    private double checkpointBalance = Double.NaN;
    // Server-computed brought-forward used as fallback when no checkpoint chains to this month
    private double serverBroughtForward = Double.NaN;

    private List<CreditCardEntity> creditCards = new ArrayList<>();
    private final OnItemClick onClick;
    private final OnTodayClick onTodayClick;
    private OnCardPurchaseClick onCardPurchaseClick;
    private OnEntryClick onEntryClick;
    private OnCardItemLongClick onCardItemLongClick;
    private int displayYear;
    private int displayMonth;

    public RecurringItemAdapter(List<RecurringItemEntity> items, OnItemClick onClick,
                                OnTodayClick onTodayClick, int displayYear, int displayMonth) {
        this.onClick = onClick;
        this.onTodayClick = onTodayClick;
        this.displayYear = displayYear;
        this.displayMonth = displayMonth;
        setItems(items);
    }

    public void setCreditCards(List<CreditCardEntity> creditCards) {
        this.creditCards = creditCards;
        notifyDataSetChanged();
    }

    public void setOnCardPurchaseClick(OnCardPurchaseClick listener) {
        this.onCardPurchaseClick = listener;
    }

    public void setOnCardItemLongClick(OnCardItemLongClick listener) {
        this.onCardItemLongClick = listener;
    }

    public void setOnEntryClick(OnEntryClick listener) {
        this.onEntryClick = listener;
    }

    public void setCheckpoint(int year, int month, int day, double balance) {
        this.checkpointYear = year;
        this.checkpointMonth = month;
        this.checkpointDay = day;
        this.checkpointBalance = balance;
        rebuild();
    }

    public void setBroughtForward(double bf) {
        this.serverBroughtForward = bf;
        rebuild();
    }

    public void setMonth(int year, int month) {
        this.displayYear = year;
        this.displayMonth = month;
        setItems(items);
    }

    public void setItems(List<RecurringItemEntity> items) {
        this.items = new ArrayList<>(items);
        rebuild();
    }

    public void setOneOffEntries(List<EntryEntity> entries) {
        this.oneOffEntries = new ArrayList<>(entries);
        rebuild();
    }

    public void setCardPurchases(List<CardPurchase> purchases) {
        this.cardPurchases = new ArrayList<>(purchases);
        rebuild();
    }

    /** Pass all entries for the displayed month so recurring items use their
     *  actual planned amount (reflecting real purchases) instead of the default. */
    public void setEntryAmounts(List<EntryEntity> allEntries) {
        entriesByItemId = new java.util.HashMap<>();
        for (EntryEntity e : allEntries) {
            if (e.recurringItemId != null) {
                entriesByItemId.computeIfAbsent(e.recurringItemId, k -> new ArrayList<>()).add(e);
            }
        }
        rebuild();
    }

    public double getChainedBroughtForward() {
        return computeChainedBroughtForward();
    }

    public double getFinalRunningBalance() {
        for (int i = runningBalances.length - 1; i >= 0; i--) {
            if (!Double.isNaN(runningBalances[i])) return runningBalances[i];
        }
        return computeChainedBroughtForward();
    }

    // ---- Core rebuild ----

    private void rebuild() {
        buildSortedContentRows();
        recomputeRunningBalances();
        buildDisplayRows();
        notifyDataSetChanged();
    }

    private void buildSortedContentRows() {
        sortedContentRows = new ArrayList<>();
        for (RecurringItemEntity item : items) {
            List<EntryEntity> occurrences = entriesByItemId.get(item.id);
            boolean hasRealEntry = occurrences != null && !occurrences.isEmpty();
            // An inactive item with no real entry for this period was never
            // actually generated server-side either (GeneratePeriodEntries only
            // materializes active items) -- counting it here would be a phantom
            // expense the server doesn't know about. If a real entry DOES exist
            // (e.g. it was active when generated, deactivated since), keep it --
            // the server's own sum doesn't care about the template's current
            // active flag for entries that already exist.
            if (!item.active && !hasRealEntry) continue;
            if (hasRealEntry) {
                // One row per real occurrence (usually one, but a four_weekly
                // item can have two this month) -- each reads its own
                // day/amount/status straight from its entry, not the template.
                for (EntryEntity e : occurrences) sortedContentRows.add(new RecurringOccurrence(item, e));
            } else if (effectiveDay(item) > 0) {
                sortedContentRows.add(item);
            }
        }
        for (EntryEntity e : oneOffEntries) {
            sortedContentRows.add(e);
        }
        for (CardPurchase p : cardPurchases) {
            sortedContentRows.add(p);
        }
        sortedContentRows.sort(Comparator.comparingInt(this::dayOf));
    }

    private int dayOf(Object row) {
        if (row instanceof RecurringItemEntity) return effectiveDay((RecurringItemEntity) row);
        if (row instanceof RecurringOccurrence) {
            Integer d = ((RecurringOccurrence) row).entry.dueDay;
            return d != null ? d : 32;
        }
        if (row instanceof EntryEntity) {
            EntryEntity e = (EntryEntity) row;
            return e.dueDay != null ? e.dueDay : 32; // after all dated items
        }
        if (row instanceof CardPurchase) {
            CardPurchase p = (CardPurchase) row;
            if (p.purchaseDate != null && p.purchaseDate.length() >= 10) {
                try { return Integer.parseInt(p.purchaseDate.substring(8, 10)); }
                catch (NumberFormatException ignored) {}
            }
        }
        return 32;
    }

    private void recomputeRunningBalances() {
        runningBalances = new double[sortedContentRows.size()];
        double broughtFwd = computeChainedBroughtForward();
        double balance = Double.isNaN(broughtFwd) ? Double.NaN : broughtFwd;

        for (int i = 0; i < sortedContentRows.size(); i++) {
            Object row = sortedContentRows.get(i);
            boolean show = !isSuppressedByCheckpoint(row);
            if (show && !Double.isNaN(balance)) {
                double amount = effectiveAmount(row);
                if (!Double.isNaN(amount)) {
                    if (isIncome(row)) balance += amount;
                    else balance -= amount;
                }
            }
            runningBalances[i] = show ? balance : Double.NaN;
        }
    }

    private void buildDisplayRows() {
        displayRows = new ArrayList<>();
        Calendar now = Calendar.getInstance();
        boolean isCurrentMonth = displayYear == now.get(Calendar.YEAR)
                && displayMonth == now.get(Calendar.MONTH) + 1;
        int todayDay = now.get(Calendar.DAY_OF_MONTH);
        boolean todayInserted = false;

        boolean hasCheckpointHere = checkpointYear == displayYear && checkpointMonth == displayMonth;
        boolean checkpointInserted = false;

        for (Object row : sortedContentRows) {
            int day = dayOf(row);
            if (hasCheckpointHere && !checkpointInserted
                    && (day > checkpointDay || (day == checkpointDay && !isIncurred(row)))) {
                displayRows.add(new CheckpointMarker(checkpointDay, checkpointBalance));
                checkpointInserted = true;
            }
            if (isCurrentMonth && !todayInserted && day >= todayDay) {
                displayRows.add(new TodayMarker(todayDay, todayBalance(todayDay)));
                todayInserted = true;
            }
            displayRows.add(row);
        }
        if (hasCheckpointHere && !checkpointInserted) {
            displayRows.add(new CheckpointMarker(checkpointDay, checkpointBalance));
        }
        if (isCurrentMonth && !todayInserted) {
            displayRows.add(new TodayMarker(todayDay, todayBalance(todayDay)));
        }
    }

    private double todayBalance(int todayDay) {
        return computeBalanceAsOf(todayDay);
    }

    // ---- Chaining ----

    private double computeChainedBroughtForward() {
        if (checkpointYear == 0 || Double.isNaN(checkpointBalance)) return serverBroughtForward;

        int displayPeriod    = displayYear * 12 + displayMonth;
        int checkpointPeriod = checkpointYear * 12 + checkpointMonth;

        if (displayPeriod < checkpointPeriod) return Double.NaN;
        // For the checkpoint's own month, anchor to the recorded balance.
        if (displayPeriod == checkpointPeriod) return checkpointBalance;
        // For any later month, the server's value is authoritative — it has real
        // entry amounts for past periods; client-side monthNet() only knows template
        // defaults and diverges from the carried-forward shown on the previous month.
        return serverBroughtForward;
    }

    /** Net of active recurring items in (year, month) with effectiveDay >= fromDay. */
    private double monthNet(int year, int month, int fromDay) {
        double net = 0;
        for (RecurringItemEntity item : items) {
            if (!item.active || item.defaultAmount == null) continue;
            int day = effectiveDayForMonth(item, year, month);
            if (day > 0 && day >= fromDay) {
                if ("income".equals(item.itemType)) net += item.defaultAmount;
                else net -= item.defaultAmount;
            }
        }
        return net;
    }

    // ---- Row helpers ----

    private double effectiveAmount(Object row) {
        if (row instanceof RecurringItemEntity) {
            RecurringItemEntity item = (RecurringItemEntity) row;
            // Charged to a card (and not that card's own repayment item, e.g.
            // "Dog pills" tagged to Jenny's card) -- folded into that card's own
            // bill server-side (see GetCardTaggedExtras) and excluded from the
            // server's own forecast totals, same reasoning as the one-off/
            // RecurringOccurrence cases below.
            if (Util.isChargedToCard(item.creditCardId, item.name, creditCards)) return Double.NaN;
            return item.defaultAmount != null ? item.defaultAmount : Double.NaN;
        }
        if (row instanceof RecurringOccurrence) {
            RecurringItemEntity item = ((RecurringOccurrence) row).item;
            EntryEntity e = ((RecurringOccurrence) row).entry;
            if (Util.isChargedToCard(item.creditCardId, item.name, creditCards)) return Double.NaN;
            return e.actualAmount != null ? e.actualAmount : e.plannedAmount;
        }
        if (row instanceof EntryEntity) {
            EntryEntity e = (EntryEntity) row;
            // A one-off tagged with a card is folded into that card's own
            // repayment entry server-side (see sumPurchasesForPeriod) and
            // excluded from the server's own forecast totals -- counting it
            // again here would double it, same reasoning as CardPurchase below.
            if (e.creditCardId != null) return Double.NaN;
            return e.effectiveAmount;
        }
        // CardPurchase: informational only, never affects running balance
        return Double.NaN;
    }

    private boolean isIncome(Object row) {
        if (row instanceof RecurringItemEntity) return "income".equals(((RecurringItemEntity) row).itemType);
        if (row instanceof RecurringOccurrence) return "income".equals(((RecurringOccurrence) row).entry.itemType);
        if (row instanceof EntryEntity) return "income".equals(((EntryEntity) row).itemType);
        return false;
    }

    // Only used for a template with no real entry yet this period -- once a real
    // entry (or entries, for a four_weekly item) exists, RecurringOccurrence
    // reads its own due_day directly instead of going through this projection.
    private int effectiveDay(RecurringItemEntity item) {
        return effectiveDayForMonth(item, displayYear, displayMonth);
    }

    private int effectiveDayForMonth(RecurringItemEntity item, int year, int month) {
        switch (item.frequency == null ? "" : item.frequency) {
            case "monthly": {
                if (item.anchorDate != null && item.anchorDate.length() >= 7) {
                    try {
                        int ay = Integer.parseInt(item.anchorDate.substring(0, 4));
                        int am = Integer.parseInt(item.anchorDate.substring(5, 7));
                        if (ay * 12 + am > year * 12 + month) return -1;
                    } catch (NumberFormatException ignored) {}
                }
                // Still due this month even with no specific day set -- place it after all
                // dated items (matches the server, which counts due_day IS NULL entries
                // unconditionally rather than dropping them).
                return item.dueDay != null ? item.dueDay : 32;
            }
            case "four_weekly":
            case "weekly": {
                if (item.anchorDate != null) {
                    int[] days = Util.cycleDaysInMonth(item.anchorDate, Util.cycleLengthDays(item.frequency), year, month);
                    return days.length > 0 ? days[0] : -1;
                }
                return item.dueDay != null ? item.dueDay : -1;
            }
            case "last_working_day":
                return Util.lastWorkingDayOfMonth(year, month);
            case "annual": {
                if (item.targetMonth != null && item.targetMonth == month) {
                    // Still due this month even with no specific day set -- place it after
                    // all dated items (matches the server, which counts due_day IS NULL
                    // entries unconditionally rather than dropping them).
                    return item.dueDay != null ? item.dueDay : 32;
                }
                return -1;
            }
            default:
                return -1;
        }
    }

    private String effectiveDayLabel(RecurringItemEntity item) {
        if (Util.cycleLengthDays(item.frequency) > 0 && item.anchorDate != null) {
            int[] days = Util.cycleDaysInMonth(item.anchorDate, Util.cycleLengthDays(item.frequency), displayYear, displayMonth);
            if (days.length == 0) return "—";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < days.length; i++) {
                if (i > 0) sb.append(", ");
                sb.append(Util.ordinal(days[i]));
            }
            return sb.toString();
        }
        int d = effectiveDay(item);
        return (d > 0 && d < 32) ? Util.ordinal(d) : "—";
    }

    public int getTodayPosition() {
        for (int i = 0; i < displayRows.size(); i++) {
            if (displayRows.get(i) instanceof TodayMarker) return i;
        }
        return -1;
    }

    // ---- RecyclerView ----

    @Override
    public int getItemViewType(int position) {
        Object row = displayRows.get(position);
        if (row instanceof TodayMarker) return TYPE_TODAY;
        if (row instanceof CheckpointMarker) return TYPE_CHECKPOINT;
        if (row instanceof CardPurchase) return TYPE_CARD_PURCHASE;
        return TYPE_ITEM;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        LayoutInflater inf = LayoutInflater.from(parent.getContext());
        if (viewType == TYPE_TODAY) {
            View v = inf.inflate(R.layout.item_today_divider, parent, false);
            return new TodayViewHolder(v);
        }
        if (viewType == TYPE_CHECKPOINT) {
            View v = inf.inflate(R.layout.item_checkpoint_divider, parent, false);
            return new CheckpointViewHolder(v);
        }
        // TYPE_ITEM and TYPE_CARD_PURCHASE both use the same layout
        View v = inf.inflate(R.layout.item_recurring_item, parent, false);
        return new ItemViewHolder(v);
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        Object row = displayRows.get(position);

        if (holder instanceof TodayViewHolder) {
            TodayMarker marker = (TodayMarker) row;
            TodayViewHolder tvh = (TodayViewHolder) holder;
            tvh.todayDay.setText(Util.ordinal(marker.day));
            tvh.todayBalance.setText(!Double.isNaN(marker.balance)
                    ? String.format(Locale.UK, "£%.2f", marker.balance) : "");
            tvh.itemView.setOnClickListener(v -> onTodayClick.onTodayClick(marker.day, marker.balance));
            return;
        }

        if (holder instanceof CheckpointViewHolder) {
            CheckpointMarker marker = (CheckpointMarker) row;
            CheckpointViewHolder cvh = (CheckpointViewHolder) holder;
            cvh.checkpointDay.setText(Util.ordinal(marker.day));
            cvh.checkpointBalance.setText(String.format(Locale.UK, "£%.2f", marker.balance));
            cvh.itemView.setOnClickListener(null);
            return;
        }

        ItemViewHolder ivh = (ItemViewHolder) holder;
        ivh.itemView.setAlpha(1f); // reset -- recycled views may carry a dimmed alpha from a paid row
        int idx = sortedContentRows.indexOf(row);
        double bal = (idx >= 0 && idx < runningBalances.length) ? runningBalances[idx] : Double.NaN;

        android.content.Context ctx = ivh.itemView.getContext();

        if (row instanceof CardPurchase) {
            CardPurchase purchase = (CardPurchase) row;
            int grey = ctx.getColor(R.color.planned);
            ivh.name.setText(purchase.description);
            ivh.name.setTextColor(grey);
            int day = dayOf(purchase);
            ivh.dueDay.setText(day <= 31 ? Util.ordinal(day) : "—");
            ivh.dueDay.setTextColor(grey);
            String cardName = "";
            for (CreditCardEntity c : creditCards) {
                if (c.id == purchase.creditCardId) { cardName = c.name; break; }
            }
            ivh.subtitle.setText(cardName);
            ivh.subtitle.setTextColor(grey);
            ivh.amount.setText(String.format(Locale.UK, "£%.2f", purchase.amount));
            ivh.amount.setTextColor(grey);
            ivh.runningBalance.setVisibility(View.GONE);
            ivh.cardIcon.setVisibility(View.VISIBLE);
            android.graphics.drawable.Drawable dcp =
                    androidx.core.graphics.drawable.DrawableCompat.wrap(
                            ctx.getDrawable(R.drawable.ic_cards)).mutate();
            androidx.core.graphics.drawable.DrawableCompat.setTint(dcp, ctx.getColor(R.color.incurred));
            ivh.cardIcon.setImageDrawable(dcp);
            ivh.itemView.setOnClickListener(onCardPurchaseClick != null
                    ? v -> onCardPurchaseClick.onClick(purchase) : null);
            Util.applyHighlight(ivh.itemView, ivh.defaultBackground, purchase.description, "expense");
            return;
        }

        // Reset colors that may have been greyed by a recycled card purchase row
        ivh.name.setTextColor(ctx.getColor(android.R.color.black));
        ivh.dueDay.setTextColor(ctx.getColor(R.color.colorPrimary));
        ivh.subtitle.setTextColor(ctx.getColor(R.color.planned));

        boolean paidByCard = false;
        if (row instanceof RecurringItemEntity || row instanceof RecurringOccurrence) {
            RecurringItemEntity item = row instanceof RecurringOccurrence
                    ? ((RecurringOccurrence) row).item : (RecurringItemEntity) row;
            EntryEntity occurrenceEntry = row instanceof RecurringOccurrence
                    ? ((RecurringOccurrence) row).entry : null;
            boolean isPaid = occurrenceEntry != null && "incurred".equals(occurrenceEntry.status);
            ivh.name.setText(item.name + (item.active ? "" : " (inactive)") + (isPaid ? " ✓" : ""));
            ivh.itemView.setAlpha(isPaid ? 0.35f : 1f);
            ivh.dueDay.setText(occurrenceEntry != null
                    ? (occurrenceEntry.dueDay != null ? Util.ordinal(occurrenceEntry.dueDay) : "—")
                    : effectiveDayLabel(item));
            String subtitle = "annual".equals(item.frequency)
                    ? (item.targetMonth != null ? monthName(item.targetMonth) : "annual")
                    : "last_working_day".equals(item.frequency) ? "last working day"
                    : "three_monthly".equals(item.frequency) ? "3 monthly"
                    : "weekly".equals(item.frequency) ? "weekly"
                    : "";
            ivh.subtitle.setText(subtitle);
            double dispAmount = effectiveAmount(row);
            ivh.amount.setText(!Double.isNaN(dispAmount)
                    ? String.format(Locale.UK, "£%.2f", dispAmount) : "—");
            paidByCard = Util.isChargedToCard(item.creditCardId, item.name, creditCards);
            String itemType = occurrenceEntry != null ? occurrenceEntry.itemType : item.itemType;
            ivh.amount.setTextColor(Util.colorForAmount(ctx, itemType, paidByCard));
            Util.applyHighlight(ivh.itemView, ivh.defaultBackground, item.name, itemType);
            boolean hasCard = item.creditCardId != null;
            if (hasCard) {
                ivh.cardIcon.setVisibility(View.VISIBLE);
                android.graphics.drawable.Drawable d =
                        androidx.core.graphics.drawable.DrawableCompat.wrap(
                                ctx.getDrawable(R.drawable.ic_cards)).mutate();
                androidx.core.graphics.drawable.DrawableCompat.setTint(d, ctx.getColor(R.color.incurred));
                ivh.cardIcon.setImageDrawable(d);
            } else {
                ivh.cardIcon.setVisibility(View.GONE);
            }
            ivh.itemView.setOnClickListener(v -> onClick.onClick(item));
            ivh.itemView.setOnLongClickListener(hasCard && onCardItemLongClick != null
                    ? v -> { onCardItemLongClick.onLongClick(item, displayYear, displayMonth); return true; }
                    : null);
        } else if (row instanceof EntryEntity) {
            EntryEntity entry = (EntryEntity) row;
            boolean isPaid = "incurred".equals(entry.status);
            ivh.name.setText(entry.name + (isPaid ? " ✓" : ""));
            ivh.itemView.setAlpha(isPaid ? 0.35f : 1f);
            ivh.dueDay.setText(entry.dueDay != null ? Util.ordinal(entry.dueDay) : "—");
            ivh.subtitle.setText(entry.decayPerWeek != null
                    ? String.format(Locale.UK, "one-off — was £%.2f, −£%.2f/wk", entry.plannedAmount, entry.decayPerWeek)
                    : "one-off");
            // A card-tagged one-off is left out of the running balance (it's
            // folded into the card's bill -- see effectiveAmount), but its own
            // amount is still shown, greyed like a card-charged recurring item.
            double amount = entry.effectiveAmount;
            boolean entryPaidByCard = entry.creditCardId != null;
            ivh.amount.setText(String.format(Locale.UK, "£%.2f", amount));
            ivh.amount.setTextColor(Util.colorForAmount(ctx, entry.itemType, entryPaidByCard));
            Util.applyHighlight(ivh.itemView, ivh.defaultBackground, entry.name, entry.itemType);
            if (entryPaidByCard) {
                ivh.cardIcon.setVisibility(View.VISIBLE);
                android.graphics.drawable.Drawable d =
                        androidx.core.graphics.drawable.DrawableCompat.wrap(
                                ctx.getDrawable(R.drawable.ic_cards)).mutate();
                androidx.core.graphics.drawable.DrawableCompat.setTint(d, ctx.getColor(R.color.incurred));
                ivh.cardIcon.setImageDrawable(d);
            } else {
                ivh.cardIcon.setVisibility(View.GONE);
            }
            ivh.itemView.setOnClickListener(onEntryClick != null
                    ? v -> onEntryClick.onClick(entry) : null);
        }

        if (!Double.isNaN(bal)) {
            ivh.runningBalance.setVisibility(View.VISIBLE);
            ivh.runningBalance.setText(String.format(Locale.UK, "Balance: £%.2f", bal));
        } else {
            ivh.runningBalance.setVisibility(View.GONE);
        }

        // Visual treatment for past items
        Calendar now = Calendar.getInstance();
        boolean isCurrentMonth = displayYear == now.get(Calendar.YEAR)
                && displayMonth == now.get(Calendar.MONTH) + 1;
        int todayDay = now.get(Calendar.DAY_OF_MONTH);
        int itemDay = dayOf(row);
        boolean isAtOrBefore = isCurrentMonth && itemDay <= todayDay && itemDay > 0;
        boolean isBeforeToday = isCurrentMonth && itemDay < todayDay && itemDay > 0;
        boolean done = isIncurred(row) || paidByCard || Double.isNaN(bal);
        if (isAtOrBefore && done) {
            // Paid, card-charged, or captured by checkpoint — dim regardless of whether today or past
            ivh.itemView.setAlpha(0.35f);
        } else if (isBeforeToday) {
            // Overdue — full opacity but name in red
            ivh.itemView.setAlpha(1f);
            ivh.name.setTextColor(ctx.getColor(R.color.negative));
        } else {
            ivh.itemView.setAlpha(1f);
        }
    }

    private String monthName(int month) {
        String[] names = new DateFormatSymbols(Locale.UK).getMonths();
        return month >= 1 && month <= 12 ? names[month - 1] : "";
    }

    /** Balance as of right now: all past items, plus any item already marked paid/received
     *  (however far its due_day is from today -- an early payment settles on its incurred
     *  date, not its nominal due_day). */
    public double getTodayBalance() {
        Calendar now = Calendar.getInstance();
        if (displayYear != now.get(Calendar.YEAR) || displayMonth != now.get(Calendar.MONTH) + 1)
            return Double.NaN;
        return computeBalanceAsOf(now.get(Calendar.DAY_OF_MONTH));
    }

    private double computeBalanceAsOf(int todayDay) {
        double result = computeChainedBroughtForward();
        if (Double.isNaN(result)) return Double.NaN;
        for (Object row : sortedContentRows) {
            // Rows already reflected in the checkpoint balance must stay excluded here too,
            // same as recomputeRunningBalances -- otherwise a row before the checkpoint gets
            // counted twice (once in checkpointBalance, once again by hasSettledBy below).
            if (isSuppressedByCheckpoint(row)) continue;
            if (!hasSettledBy(row, todayDay)) continue;
            double amount = effectiveAmount(row);
            if (!Double.isNaN(amount)) {
                if (isIncome(row)) result += amount;
                else result -= amount;
            }
        }
        return result;
    }

    /** Whether a row's effect on the balance has already happened by todayDay -- a
     *  not-yet-incurred row only counts once its due_day has passed, but an incurred
     *  row goes by its real incurredDate, so an item settled early (e.g. a four-weekly
     *  pension received a few days before its nominal due_day) is picked up even
     *  though due_day itself still lies in the future. */
    private boolean hasSettledBy(Object row, int todayDay) {
        if (isIncurred(row)) {
            int cmp = Util.compareIsoDate(incurredDateOf(row), displayYear, displayMonth, todayDay);
            return cmp == Util.DATE_UNKNOWN ? dayOf(row) <= todayDay : cmp <= 0;
        }
        return dayOf(row) < todayDay;
    }

    /** Whether a row's effect on the balance is already baked into checkpointBalance --
     *  paid/received rows go by their real incurredDate against the checkpoint's full date
     *  (a settle date can land in a different calendar month than due_day implies), while
     *  not-yet-incurred rows have no settle date yet, so those go by due_day vs checkpointDay. */
    private boolean isSuppressedByCheckpoint(Object row) {
        if (checkpointYear != displayYear || checkpointMonth != displayMonth) return false;
        if (isIncurred(row)) {
            int cmp = Util.compareIsoDate(incurredDateOf(row), checkpointYear, checkpointMonth, checkpointDay);
            return cmp == Util.DATE_UNKNOWN ? dayOf(row) <= checkpointDay : cmp <= 0;
        }
        return dayOf(row) < checkpointDay;
    }

    private boolean isIncurred(Object row) {
        if (row instanceof RecurringOccurrence)
            return "incurred".equals(((RecurringOccurrence) row).entry.status);
        if (row instanceof EntryEntity)
            return "incurred".equals(((EntryEntity) row).status);
        return false;
    }

    private String incurredDateOf(Object row) {
        if (row instanceof RecurringOccurrence) return ((RecurringOccurrence) row).entry.incurredDate;
        if (row instanceof EntryEntity) return ((EntryEntity) row).incurredDate;
        return null;
    }

    @Override
    public int getItemCount() {
        return displayRows.size();
    }

    static class ItemViewHolder extends RecyclerView.ViewHolder {
        TextView dueDay, name, subtitle, amount, runningBalance;
        android.widget.ImageView cardIcon;
        final android.graphics.drawable.Drawable defaultBackground;
        ItemViewHolder(View itemView) {
            super(itemView);
            defaultBackground = itemView.getBackground();
            dueDay = itemView.findViewById(R.id.dueDay);
            name = itemView.findViewById(R.id.name);
            subtitle = itemView.findViewById(R.id.subtitle);
            amount = itemView.findViewById(R.id.amount);
            runningBalance = itemView.findViewById(R.id.runningBalance);
            cardIcon = itemView.findViewById(R.id.cardIcon);
        }
    }

    static class TodayViewHolder extends RecyclerView.ViewHolder {
        TextView todayDay, todayBalance;
        TodayViewHolder(View itemView) {
            super(itemView);
            todayDay = itemView.findViewById(R.id.todayDay);
            todayBalance = itemView.findViewById(R.id.todayBalance);
        }
    }

    static class CheckpointViewHolder extends RecyclerView.ViewHolder {
        TextView checkpointDay, checkpointBalance;
        CheckpointViewHolder(View itemView) {
            super(itemView);
            checkpointDay = itemView.findViewById(R.id.checkpointDay);
            checkpointBalance = itemView.findViewById(R.id.checkpointBalance);
        }
    }
}
