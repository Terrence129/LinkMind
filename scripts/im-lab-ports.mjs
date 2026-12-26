// Only numeric ports may vary. A fixture must never point at an external host.
export function labPort(name, fallback) {
    const port=Number(process.env[name] ?? fallback);
    if (!Number.isInteger(port) || port<1024 || port>65535 || port===5432) throw new Error('Invalid lab port '+name);
    return port;
}
