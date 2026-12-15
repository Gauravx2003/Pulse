/**
 * Team utilization heatmap presentation, shared by People (`TeamUtilizationView.vue`) and PODs (change
 * pod-utilization-prototype, design decision 1): cell tooltips, the breakdown drawer's formula lines and the forecast
 * issue columns. Moved unchanged from `TeamUtilizationView.vue`, so a person's tooltips and breakdowns read the same
 * in both views.
 */
import { formatDate } from '@/ui/format.js';
import { pushedSplit, pushText } from '../work/push.js';
import { num, statusLabel } from '../work/presentation.js';

// the issues a tooltip lists before "+n more"
export const TIP_ISSUES = 3;

const EXCLUDED_REASONS = { leave: 'leave', visit: 'visit', holiday: 'holiday' };

export function more(list) {
  return list.length > TIP_ISSUES ? [`+${list.length - TIP_ISSUES} more`] : [];
}

// "4 h ÷ 8 h + 3 h ÷ 6 h": each source over its own hours, as the server adds them (TeamViews.dayUtilization)
function dayParts(b) {
  const inProgress = `${num(b.inProgressHours)} h / ${num(b.dayHours, 0)} h`;
  const worklog = `${num(b.worklogHours)} h logged / ${num(b.focus, 0)} h focus`;

  if (b.worklogHours > 0 && b.inProgressHours > 0) {
    return `${inProgress} + ${worklog}`;
  }

  return b.worklogHours > 0 ? worklog : inProgress;
}

export function excludedNote(f) {
  const days = f?.excluded ?? [];

  if (!days.length) {
    return '';
  }

  return `Leaves out ${days.length} ${days.length === 1 ? 'day' : 'days'}: ${days
    .map((d) => `${EXCLUDED_REASONS[d.reason] ?? d.reason} ${formatDate(d.date)}`)
    .join(', ')}`;
}

export function dayTip(cell) {
  const b = cell.breakdown;
  const issues = b.issues ?? [];
  const lines = [`${formatDate(cell.date)} · ${num(cell.value, 0)}% (${dayParts(b)})${b.capped ? ` · ${num(b.uncappedPct, 0)}% capped` : ''}`];

  const split = pushedSplit(b.inProgressHours + b.worklogHours, b.pushedHours);

  if (split) {
    lines.push(split);
  }

  issues
    .slice(0, TIP_ISSUES)
    .forEach((i) => lines.push(`${i.key ?? '—'} — ${num(i.hoursCounted)} h · ${statusLabel(i)}${i.push ? ` · ${pushText(i.push)}` : ''}`));

  if (!issues.length) {
    lines.push('No issue hours on this day');
  }

  return [...lines, ...more(issues)];
}

export function forecastTip(cell, f) {
  const issues = f.issues ?? [];
  const lines = [
    `Forecast · ${num(cell.value, 0)}% (${num(f.remainingHours)} h remaining ÷ ${num(f.capacityHoursLeft)} h capacity left)`,
  ];

  issues.slice(0, TIP_ISSUES).forEach((i) => lines.push(`${i.key} — ${num(i.remainingHours)} h`));

  if (!issues.length) {
    lines.push('No open issues');
  }

  const note = excludedNote(f);

  return [...lines, ...more(issues), ...(note ? [note] : [])];
}

/** The live forecast's formula lines: capacity left, then the forecast. */
export function forecastLines(f) {
  return [
    `Capacity left: ${num(f.capacityDays, 0)} working ${f.capacityDays === 1 ? 'day' : 'days'} × ${num(f.focus, 0)} h focus = ${num(f.capacityHoursLeft)} h`,
    `Forecast: ${num(f.remainingHours)} h remaining ÷ ${num(f.capacityHoursLeft)} h capacity left = ${num(f.util, 0)}%`,
  ];
}

/** A logged day's formula lines: in progress, worklogs, and the day (`value` is the cell's capped value). */
export function dayLines(d, value) {
  const inProgress = d.dayHours ? (d.inProgressHours / d.dayHours) * 100 : 0;
  const worklog = d.focus ? (d.worklogHours / d.focus) * 100 : 0;

  return [
    `In progress: ${num(d.inProgressHours)} h ÷ ${num(d.dayHours, 0)} h working day = ${num(inProgress, 0)}%`,
    `Worklogs: ${num(d.worklogHours)} h ÷ ${num(d.focus, 0)} h focus = ${num(worklog, 0)}%`,
    // the real sum first, so the listed issues add up to the lines above; the cell shows the capped value
    `Day: ${num(inProgress, 0)}% + ${num(worklog, 0)}% = ${num(d.uncappedPct ?? value, 0)}%${d.capped ? ` → capped at ${num(value, 0)}%` : ''}`,
  ];
}

/** The Period utilization formula lines: the figures shown, then today's data when it differs (a frozen sprint). */
export function periodLines(b) {
  const lines = [
    `Hours logged: ${num(b.loggedHours)} h`,
    `Capacity: ${num(b.workDays, 0)} working ${b.workDays === 1 ? 'day' : 'days'} × ${num(b.dayHours, 0)} h = ${num(b.capacityHours)} h`,
    `Utilization: ${num(b.loggedHours)} h ÷ ${num(b.capacityHours)} h = ${num(b.utilization, 0)}%`,
  ];

  if (b.changed && b.current) {
    const c = b.current;

    lines.push(`Today's data: ${num(c.loggedHours)} h ÷ (${num(c.workDays, 0)} × ${num(b.dayHours, 0)} h = ${num(c.capacityHours)} h) = ${num(c.utilization, 0)}%`);
  }

  return lines;
}

export const FORECAST_ISSUE_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'summary', label: 'Summary' },
  { key: 'status', label: 'Status' },
  { key: 'due', label: 'Due' },
  { key: 'hours', label: 'Remaining', num: true },
];
