// Persisted daily send counter: <dataDir>/state.json
// { "date": "2026-12-22", "sentToday": 3 }
// The date is the device-local calendar date; a new day resets the count.
// Writes are atomic (temp file + rename) so a killed process cannot leave
// a half-written state file behind.

import fs from 'node:fs';
import path from 'node:path';
import { todayKey } from './util.js';

export class DailyCounter {
  constructor(dataDir) {
    this.filePath = path.join(dataDir, 'state.json');
    this.date = todayKey();
    this.sentToday = 0;
    this.load();
  }

  load() {
    try {
      const raw = JSON.parse(fs.readFileSync(this.filePath, 'utf8'));
      if (raw && raw.date === todayKey() && Number.isFinite(Number(raw.sentToday))) {
        this.date = raw.date;
        this.sentToday = Math.max(0, Math.floor(Number(raw.sentToday)));
        return;
      }
    } catch {
      // Missing or corrupt state file: start from zero for today.
    }
    this.date = todayKey();
    this.sentToday = 0;
  }

  // Returns true when the calendar day rolled over (and the counter reset).
  refreshDay() {
    const today = todayKey();
    if (today !== this.date) {
      this.date = today;
      this.sentToday = 0;
      this.save();
      return true;
    }
    return false;
  }

  count() {
    this.refreshDay();
    return this.sentToday;
  }

  increment() {
    this.refreshDay();
    this.sentToday += 1;
    this.save();
    return this.sentToday;
  }

  save() {
    try {
      fs.mkdirSync(path.dirname(this.filePath), { recursive: true });
      const tmpPath = `${this.filePath}.tmp`;
      fs.writeFileSync(tmpPath, JSON.stringify({ date: this.date, sentToday: this.sentToday }));
      fs.renameSync(tmpPath, this.filePath);
    } catch {
      // A failed save only risks the cap resetting after a restart; the
      // in-memory count still applies for this process. Never throw here.
    }
  }
}
