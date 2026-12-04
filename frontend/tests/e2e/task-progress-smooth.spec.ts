import { test, expect, type Page } from '@playwright/test';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

// The task bar is a time-based estimate, refreshed every 3s. It must glide
// between refreshes instead of snapping once per poll. The stub reports a
// fractional value because integer rounding would itself reintroduce steps on
// long-running tables.
const artifactDir = fileURLToPath(new URL('./artifacts', import.meta.url));
const FIRST = 41.7;
const STEP = 2.5;

async function stubTaskStatus(page: Page) {
  let calls = 0;
  await page.route('**/api/v1/tasks/status', route => {
    // Hold the first two responses so the initial value can be measured before
    // the transition starts, then advance by a constant step.
    const progress = FIRST + STEP * Math.max(0, calls - 1);
    calls += 1;
    return route.fulfill({
      json: [
        {
          id: 90714,
          sid: 1,
          tbl: 'ods.stub_progress',
          status: 'R',
          start_time: '2026-12-04 10:00:00',
          progress,
          overdue: false,
          node_name: 'stub-node',
        },
      ],
    });
  });
}

test('task progress glides between polls instead of jumping', async ({ page }) => {
  await stubTaskStatus(page);
  await page.goto('/task');

  const bar = page.locator('.task-progress__bar .v-progress-linear__determinate').first();
  await expect(bar).toBeVisible();

  // Initial mount does not animate, so the width is exactly the reported
  // fractional value; a floored/rounded backend value would read 41%.
  const initial = await page.evaluate(() => {
    const el = document.querySelector(
      '.task-progress__bar .v-progress-linear__determinate'
    ) as HTMLElement;
    const track = el.parentElement as HTMLElement;
    return (el.getBoundingClientRect().width / track.getBoundingClientRect().width) * 100;
  });
  expect(initial).toBeGreaterThan(41.3);
  expect(initial).toBeLessThan(42.2);

  const samples = await page.evaluate(async () => {
    const el = document.querySelector(
      '.task-progress__bar .v-progress-linear__determinate'
    ) as HTMLElement;
    const track = el.parentElement as HTMLElement;
    const out: { t: number; ratio: number }[] = [];
    const started = performance.now();
    while (performance.now() - started < 15000) {
      out.push({
        t: performance.now(),
        ratio: (el.getBoundingClientRect().width / track.getBoundingClientRect().width) * 100,
      });
      await new Promise(resolve => setTimeout(resolve, 100));
    }
    return out;
  });

  expect(samples.length).toBeGreaterThan(50);
  let moved = 0;
  let maxSpeed = 0;
  for (let i = 1; i < samples.length; i += 1) {
    const dt = (samples[i].t - samples[i - 1].t) / 1000;
    const dw = samples[i].ratio - samples[i - 1].ratio;
    moved += Math.max(0, dw);
    if (dt >= 0.05) {
      maxSpeed = Math.max(maxSpeed, Math.abs(dw) / dt);
    }
  }

  fs.mkdirSync(artifactDir, { recursive: true });
  fs.writeFileSync(
    path.join(artifactDir, 'task-progress-smooth.json'),
    JSON.stringify(
      {
        generatedAt: new Date().toISOString(),
        first: FIRST,
        step: STEP,
        initial,
        moved,
        maxSpeed,
        samples,
      },
      null,
      2
    )
  );
  await page.locator('.task-progress').screenshot({
    path: path.join(artifactDir, 'task-progress-smooth.png'),
  });

  // At least one full poll increment must land inside the window; the bar
  // advances...
  expect(moved).toBeGreaterThan(2.5);
  // ...at the poll cadence (2.5% over 3s ≈ 0.83%/s), never snapping a whole
  // step within the default 200ms easing (which would peak above 12%/s).
  expect(maxSpeed).toBeLessThan(5);
});
