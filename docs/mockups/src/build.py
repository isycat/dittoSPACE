import importlib, sys, common
for m in sys.argv[1:] or ["p_index", "p_signin", "p_overview", "p_items", "p_item", "p_chat", "p_agents", "p_deliveries", "p_settings", "p_companion"]:
    try: importlib.import_module(m)
    except ModuleNotFoundError as e:
        if e.name != m: raise
print(common.build())
