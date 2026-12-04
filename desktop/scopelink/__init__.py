"""Client for a ZT703S running OpenOSC. `Scope` is usable from scripts; `scopelink.ui` is the app."""

from .device import Frame, LinkError, Scope, Trace, save_csv

__all__ = ["Frame", "LinkError", "Scope", "Trace", "save_csv"]
