import { useState, type ReactNode } from "react";
import { duration } from "./shared";

/** An hour or a day. */
export interface Slot {
  from: string;
  to: string;
}

export interface Series<T> {
  name: string;
  /** A colour of styles.css. */
  tone: "main" | "bad" | "other" | "second";
  /** Nothing if there was nothing to measure. */
  of: (slot: T) => number | null;
}

export const count = (n: number) => n.toLocaleString("en");

/** @returns such as "85 ms", "1.4 s" or "2 min 5 s" */
export function millis(ms: number): string {
  if (ms < 999.5) return `${ms < 10 ? Math.round(ms * 10) / 10 : Math.round(ms)} ms`;
  const seconds = ms / 1000;
  return seconds < 10 ? `${Math.round(seconds * 10) / 10} s` : duration(seconds);
}

export function Tile({ name, value, note }: { name: string; value: string; note?: string }) {
  return <div className="tile"><span>{name}</span><strong>{value}</strong>{note && <span>{note}</span>}</div>;
}

const isDay = (slot: Slot) => Date.parse(slot.to) - Date.parse(slot.from) > 14_400_000;

const day = (slot: Slot) => new Date(slot.from).toLocaleDateString(undefined, { day: "numeric", month: "short" });

/** Short under the chart, and with the day of the week in a tooltip. */
export function slotName(slot: Slot, short = false): string {
  const from = new Date(slot.from);
  if (isDay(slot)) return from.toLocaleDateString(undefined, short ? { day: "numeric", month: "short" } : { weekday: "short", day: "numeric", month: "short" });
  const time = from.toLocaleTimeString(undefined, { timeStyle: "short" });
  return short ? time : `${from.toLocaleDateString(undefined, { weekday: "short" })} ${time}`;
}

/** @returns the end of the axis: 1, 2 or 5 with zeros, and even, so that its middle is a whole number too */
function roundUp(most: number): number {
  for (let size = 1; ; size *= 10) {
    for (const step of [2, 4, 10]) if (most <= step * size) return step * size;
  }
}

/** The same for a time in milliseconds. */
export function roundUpMillis(most: number): number {
  return [2, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000].find((limit) => most <= limit) ?? roundUpTime(most / 1000) * 1000;
}

export const axisMillis = (ms: number) => (ms < 1000 ? `${ms} ms` : axisTime(ms / 1000));

/** The same for a time, in seconds. */
export function roundUpTime(most: number): number {
  return [2, 10, 20, 60, 120, 240, 600, 1200, 3600].find((limit) => most <= limit) ?? Math.ceil(most / 7200) * 7200;
}

export const axisTime = (seconds: number) => (seconds < 60 ? `${seconds} s` : seconds < 7200 ? `${seconds / 60} min` : `${seconds / 3600} h`);

const share = (value: number | null, top: number) => (value === null ? null : value / top);

/** A line with gaps where there is no value. A value without a neighbour is a dot. */
function Line({ tone, heights, active }: { tone: string; heights: (number | null)[]; active: number | null }) {
  const x = (i: number) => ((i + 0.5) / heights.length) * 100;
  const has = (i: number) => (heights[i] ?? null) !== null;
  const path = heights.map((height, i) => (height === null ? "" : `${has(i - 1) ? "L" : "M"}${x(i)} ${100 - height * 100}`)).join("");
  return (
    <div className={`line ${tone}`}>
      <svg viewBox="0 0 100 100" preserveAspectRatio="none" aria-hidden><path d={path} /></svg>
      {heights.map((height, i) => height !== null && (i === active || (!has(i - 1) && !has(i + 1))) && (
        <i key={i} style={{ left: `${x(i)}%`, bottom: `${height * 100}%` }} />
      ))}
    </div>
  );
}

/** Columns over time, one on the other if there are several series, or a line for each. */
export function Chart<T extends Slot>({ title, slots, series, show, end = roundUp, axis = show, lines = false }: {
  title: string;
  slots: T[];
  series: Series<T>[];
  show: (n: number) => string;
  end?: (most: number) => number;
  axis?: (n: number) => string;
  lines?: boolean;
}): ReactNode {
  const [active, setActive] = useState<number | null>(null);
  const total = (slot: T) => {
    const values = series.map((each) => each.of(slot) ?? 0);
    return lines ? Math.max(...values) : values.reduce((sum, value) => sum + value, 0);
  };
  const top = end(Math.max(...slots.map(total)));
  const labelled = Math.ceil(slots.length / 4);
  const long = Date.parse(slots[slots.length - 1].to) - Date.parse(slots[0].from) > 172_800_000;
  const shown = active === null ? undefined : slots[active];
  return (
    <figure className="chart">
      <figcaption>{title}</figcaption>
      {series.length > 1 && (
        <div className="legend">{series.map((each) => <span key={each.name}><i className={each.tone} />{each.name}</span>)}</div>
      )}
      <div className="plot" onPointerLeave={() => setActive(null)}>
        {[top, top / 2, 0].map((value) => (
          <div key={value} className="grid" style={{ bottom: `${(value / top) * 100}%` }}><span>{axis(value)}</span></div>
        ))}
        <div className="columns">
          {slots.map((slot, i) => (
            <div key={slot.from} className={`column${i === active ? " active" : ""}`} tabIndex={0} role="img"
              aria-label={`${slotName(slot)}: ${series.map((each) => `${each.name} ${text(each.of(slot), show)}`).join(", ")}`}
              onPointerEnter={() => setActive(i)} onFocus={() => setActive(i)} onBlur={() => setActive(null)}>
              {!lines && series.map((each) => {
                const value = each.of(slot) ?? 0;
                return value > 0 && <span key={each.name} className={each.tone} style={{ height: `${(value / top) * 100}%` }} />;
              }).reverse()}
            </div>
          ))}
        </div>
        {lines && series.map((each) => <Line key={each.name} tone={each.tone} heights={slots.map((slot) => share(each.of(slot), top))} active={active} />)}
        {shown && active !== null && (
          <div className="tip" style={active < slots.length / 2 ? { left: `${((active + 1) / slots.length) * 100}%` } : { right: `${(1 - active / slots.length) * 100}%` }}>
            <span>{slotName(shown)}</span>
            {series.map((each) => <div key={each.name}><i className={each.tone} /><strong>{text(each.of(shown), show)}</strong> {each.name}</div>)}
          </div>
        )}
      </div>
      <div className="axis">
        {slots.map((slot, i) => i % labelled === 0 && (
          <span key={slot.from} style={{ left: `${(i / slots.length) * 100}%` }}>{long ? day(slot) : slotName(slot, true)}</span>
        ))}
      </div>
    </figure>
  );
}

const text = (value: number | null, show: (n: number) => string) => (value === null ? "None" : show(value));
