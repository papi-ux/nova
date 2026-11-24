# Understand a stream before changing it

These Android features are in development for 1.5.1. They are not part of the
published 1.5.0 builds. Nova's native Linux client has its own settings and reports.

## What a PC allows

Open a PC's menu and choose **Host features**. It explains what that host reported
for launching, watching or resuming, its game list, input, clipboard, host commands
and virtual displays. A withheld permission points you to the host's paired-device
settings. A host that does not publish a field reads **Not reported**; Nova does
not infer features from an Apollo, Sunshine or other host name.

While a PC is offline, **Last reported** describes its earlier reply and shows its
age. That record belongs to the same paired certificate. It cannot grant access,
authorize a launch or prove that a feature still works. A launch asks the host
again. If the host refuses with a permission error, Nova can explain the launch or
watch permission that this attempt's reply reported missing.

A host advertising a virtual display does not establish that its driver is ready.
The page distinguishes a reported setup problem from an unreported driver state.
It is not an end-to-end compatibility test.

## Where settings come from

In a game's **Play Setup**, open **Where settings come from**. Each field separates
the requested value and its source from the host's last confirmed answer:

- A choice made for this game takes priority where the existing launch resolver
  already gives it priority.
- A generated Saver, Recommended or Max picture preset is named as the source of
  the values it generates. Dormant Custom settings are not shown as their source.
- Otherwise, the page names the Settings Profile supplying the field, including a
  matching network rule when that rule selected the actual supplying profile.
- Values inherited from this device's settings include defaults unless changed.
  Android does not retain a separate history proving who first chose a default.
- On a metered connection, bitrate uses the metered setting or its quarter-bitrate
  default, as the existing launch path does.

Host values come from the original completed host check for that settings profile.
Local resolution or frame-rate choices are not relabelled as a host decision.
A check still running, a failed check or an answer for different settings reads
**Host value not confirmed**. Device limits can adjust requests, and the host is
checked again when you play. Opening the page changes no settings.

## Link observations in reports

Stream reports, recaps and working-baseline comparisons can include available
Wi-Fi signal, frequency, standard and radio link rates. Nova reads no Wi-Fi name,
BSSID, MAC address, location or scan results for these facts. Missing permissions,
unsupported API fields and non-Wi-Fi or VPN routes remain unknown. A radio link
rate is not a speed test or measured stream throughput.

Repeated video-loss bursts use fresh cumulative decoder media counters from one
connection. Four bursts must have similar spacing, between 30 seconds and 10
minutes, before a period is reported. A reset or connection change retires the
pattern. Short decoder silences can be counted when fresh frames resume with
valid monotonic counters; an observation gap over 30 seconds retires continuity.
This does not detect every visible stutter or identify Wi-Fi scans as its cause.

Live reports require current samples. An end-of-stream recap can retain the last
observations for up to 30 minutes, with their ages, so a final network interruption
does not erase the earlier evidence. Old baselines without link facts still load.
No pattern means **not established**, rather than a healthy-network verdict.
These facts never trigger tuning or replace Doctor's existing evidence rules.
