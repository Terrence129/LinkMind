// Read at startup to restore saved appearance, before the settings dialog is loaded.
export type Appearance = {
    theme: 'system' | 'light' | 'dark';
    font: 'system' | 'serif' | 'mono';
    density: 'comfortable' | 'compact';
    size: number;
};
export const fontSizes = [12, 13, 14, 15, 16, 17, 18, 20, 22];
