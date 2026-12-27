import { useState } from "react";
import { tr } from "../../../shared/i18n";
import { SourceSelect } from "../../../shared/ui/SourceSelect";
import { STORAGE_KEYS } from "../../../shared/storage/storage";
import { nativePlatform, preference, type Preference } from "./engine";

export function EngineChoice({ tv = false }: { tv?: boolean }) {
  const [value, setValue] = useState(preference);
  if (!nativePlatform || !("__TAURI_INTERNALS__" in window)) return null;
  const label = tr("player.directEngine");
  const options = [
    { value: "auto", label: tr("player.engineAuto") },
    { value: "native", label: tr("player.engineNative") },
    { value: "web", label: tr("player.engineWeb") },
  ] as const;
  const choose = (next: string) => {
    try {
      localStorage.setItem(STORAGE_KEYS.directPlayer, next);
      setValue(next as Preference);
    } catch { setValue(preference()); }
  };
  if (tv) return (
    <div className="tv-pref-card tv-pref-toggle-row">
      <h3>{label}</h3>
      <div className="tv-options" role="radiogroup" aria-label={label} data-tv-region="direct-engine">
        {options.map(option => <button key={option.value} role="radio" aria-checked={value === option.value}
          data-tv-focus={`direct-engine-${option.value}`} onClick={() => choose(option.value)}>{option.label}</button>)}
      </div>
    </div>
  );
  return (
    <div className="ios-settings-row">
      <div className="flex-1 min-w-0 text-[14px] text-on">{label}</div>
      <SourceSelect label={label} value={value} groups={[{ options }]} onChange={choose} />
    </div>
  );
}
