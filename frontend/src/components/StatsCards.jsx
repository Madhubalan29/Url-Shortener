import React from 'react';

/**
 * Stats shown at the top of the dashboard.
 *
 * The dashboard only has the first page of URLs (size=20) in memory, so these
 * numbers are explicitly labelled as "loaded" — otherwise a user with 500 URLs
 * would read "Active URLs: 20" and think they had lost links. Fixing the
 * pagination properly is on Fix 1's list; until then, honesty in labels.
 *
 * Top Country is also removed here: nothing in the pipeline sets a country on
 * clicks today, so this card always showed "—". We hide it rather than
 * pretend. It will come back with Fix 0.9 if we add a real GeoIP lookup.
 */
export default function StatsCards({ urls, totalClicksLoaded }) {
  const activeUrls = urls?.length || 0;

  const stats = [
    { icon: '🔗', value: activeUrls,        label: 'URLs loaded (this page)' },
    { icon: '📊', value: totalClicksLoaded, label: 'Clicks on loaded URLs' },
    { icon: '⚡', value: activeUrls > 0 ? Math.round(totalClicksLoaded / activeUrls) : 0, label: 'Avg clicks / loaded URL' },
  ];

  const formatNumber = (num) => {
    if (typeof num !== 'number') return num;
    if (num >= 1_000_000) return (num / 1_000_000).toFixed(1) + 'M';
    if (num >= 1_000)     return (num / 1_000).toFixed(1) + 'K';
    return num.toString();
  };

  return (
    <div className="stats-grid">
      {stats.map((stat, i) => (
        <div className="stat-card" key={i}>
          <div className="stat-card-icon">{stat.icon}</div>
          <div className="stat-card-value">{formatNumber(stat.value)}</div>
          <div className="stat-card-label">{stat.label}</div>
        </div>
      ))}
    </div>
  );
}
