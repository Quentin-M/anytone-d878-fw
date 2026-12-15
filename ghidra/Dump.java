// Post-analysis: decompile every function, dump strings with their referencing functions.
import ghidra.app.script.GhidraScript;
import ghidra.app.decompiler.*;
import ghidra.program.model.listing.*;
import ghidra.program.model.symbol.*;
import java.io.*;

public class Dump extends GhidraScript {
    @Override
    public void run() throws Exception {
        String out = getScriptArgs()[0];
        FunctionManager fm = currentProgram.getFunctionManager();
        DecompInterface ifc = new DecompInterface();
        ifc.openProgram(currentProgram);
        int n = 0, bad = 0;
        try (PrintWriter w = new PrintWriter(new FileWriter(out + "/decomp.c"))) {
            for (Function f : fm.getFunctions(true)) {
                DecompileResults r = ifc.decompileFunction(f, 90, monitor);
                w.printf("%n// ==== FUNC %s %s%n", f.getEntryPoint(), f.getName());
                if (r != null && r.decompileCompleted()) { w.print(r.getDecompiledFunction().getC()); n++; }
                else { w.println("// decompile failed: " + (r == null ? "null" : r.getErrorMessage())); bad++; }
            }
        }
        try (PrintWriter w = new PrintWriter(new FileWriter(out + "/strings_xrefs.txt"))) {
            for (Data d : currentProgram.getListing().getDefinedData(true)) {
                if (!d.hasStringValue()) continue;
                StringBuilder sb = new StringBuilder();
                for (Reference ref : getReferencesTo(d.getAddress())) {
                    Function f = getFunctionContaining(ref.getFromAddress());
                    sb.append(' ').append(ref.getFromAddress()).append('@').append(f == null ? "-" : f.getName());
                }
                w.printf("%s\t%s\t%s%n", d.getAddress(), String.valueOf(d.getValue()).replace("\n", "\\n"), sb);
            }
        }
        try (PrintWriter w = new PrintWriter(new FileWriter(out + "/functions.txt"))) {
            for (Function f : fm.getFunctions(true)) {
                w.printf("%s\t%s\t%d\tcallers=%d%n", f.getEntryPoint(), f.getName(), f.getBody().getNumAddresses(), f.getCallingFunctions(monitor).size());
            }
        }
        println("decompiled " + n + " failed " + bad);
    }
}
