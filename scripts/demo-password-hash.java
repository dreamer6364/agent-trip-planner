// 生成演示账号的 BCrypt 口令哈希（JDK 21+ 单文件源码执行，无需编译）。
//
// 用法（jAR 路径换成你本地 ~/.m2 里的实际版本）：
//   java -cp "<spring-security-crypto.jar>;<spring-jcl.jar>" \
//        scripts/demo-password-hash.java "Test@123"
//
// 输出三行：每行一个 60 字符的 BCrypt(rounds=10) 哈希 + 长度 + 自校验结果。
// 三个哈希各自独立加盐，同一口令也应当互不相同。
//
// 之所以要这个脚本：init-sql/manual/03_test_data.sql 里的演示账号曾经填的是
// 手写的伪哈希（长度非 60、三个账号完全一样），BCryptPasswordEncoder.matches()
// 直接返回 false，演示账号永远登不进去（ISSUE-053）。哈希只能由真实实现产出，
// 不能手写。

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

public class DemoPasswordHash {
    public static void main(String[] args) {
        String raw = args.length > 0 ? args[0] : "Test@123";
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
        for (int i = 0; i < 3; i++) {
            String hash = encoder.encode(raw);
            System.out.println(hash + "  len=" + hash.length() + "  matches=" + encoder.matches(raw, hash));
        }
    }
}
