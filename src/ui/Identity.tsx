import React from 'react';
import Svg, {Circle, Defs, G, Path, Pattern, Rect} from 'react-native-svg';
import {colors as c} from './common';

// A drafting grid and a pair of registration marks frame the same tab as the launcher icon.
export function BookmarkDiagram() {
  return <Svg width="100%" height="199" viewBox="0 0 320 199" accessible={false}>
    <Defs><Pattern id="grid" width="16" height="16" patternUnits="userSpaceOnUse">
      <Circle cx="1" cy="1" r="0.7" fill={c.line} />
    </Pattern></Defs>
    <Rect width="320" height="199" fill="url(#grid)" />
    <G fill="none">
      <Path stroke={c.muted} d="M6 22V7H21M299 7H314V22M6 177V192H21M299 192H314V177" />
      <Path stroke={c.sand} strokeWidth="3" d="M122 69L136 55H198V147L160 124L122 147Z" />
      <Path stroke={c.accent} strokeWidth="6" d="M137 79H183M137 94H171" />
    </G>
    <Path fill={c.accent} d="M20 95L29 100L20 105ZM300 95L291 100L300 105Z" />
  </Svg>;
}
