package dev.alkon.testcontainers;

import java.io.ByteArrayOutputStream;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import static org.junit.jupiter.api.Assertions.*;
import static java.nio.charset.StandardCharsets.UTF_8;

@EnabledOnOs({OS.LINUX,OS.MAC})
class WslcCliTest {
    @Test void exercisesProcessBoundaryWithAFakeExecutable()throws Exception{
        Path home=Files.createTempDirectory(Path.of("target"),"fake-wslc-");
        Path executable=home.resolve("wslc-fake");
        Files.writeString(executable, """
            #!/bin/sh
            here=$(dirname "$0")
            id=0123456789abcdef0123456789abcdef
            case "$1 $2" in
              "container list")
                if [ -f "$here/running" ] || { [ -f "$here/existing" ] && [ "$5" = "--all" ]; }; then
                  printf '%s\\n' "$id"
                fi ;;
              "container stop") rm -f "$here/running" ;;
              "container remove") rm -f "$here/running" "$here/existing" ;;
              "container logs") printf 'ready\\n'; printf 'diagnostic\\n' >&2 ;;
              *) case "$1" in
                pull) [ "$2" = "redis:7" ] || exit 3 ;;
                run) touch "$here/running" "$here/existing"; printf '%s\\n' "$id" ;;
                exec) printf 'out\\n'; printf 'err\\n' >&2; exit 9 ;;
                *) exit 2 ;;
              esac ;;
            esac
            """, UTF_8);
        assertTrue(executable.toFile().setExecutable(true));
        try(WslcCli cli=new WslcCli(executable.toAbsolutePath().toString())){
            assertTrue(cli.available());
            cli.pull("redis:7");
            var spec=new RuntimeBackend.Spec("tc-wslc-fixture","redis:7",List.of("S=a b"),List.of(),"","","",Map.of(),Map.of(6379,49152));
            String id=cli.start(spec);assertEquals("0123456789abcdef0123456789abcdef",id);
            assertEquals(new RuntimeBackend.State(true,true),cli.state(id));
            var result=cli.exec(spec.name(),List.of("echo","example"),"");
            assertEquals(9,result.exitCode());assertEquals("out\n",new String(result.stdout(),UTF_8));
            var out=new ByteArrayOutputStream();cli.logs(spec.name(),false,"all",false,true,true,out);
            assertTrue(out.toString(UTF_8).contains("ready"));assertTrue(out.toString(UTF_8).contains("diagnostic"));
            cli.stop(spec.name());
            assertEquals(new RuntimeBackend.State(false,true),cli.state(id));
            cli.remove(spec.name());assertEquals(new RuntimeBackend.State(false,false),cli.state(id));
            assertThrows(java.io.IOException.class,()->cli.pull("missing:1"));
        }finally{
            try(var paths=Files.walk(home)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        }
    }
}
