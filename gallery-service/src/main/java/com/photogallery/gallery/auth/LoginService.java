package com.photogallery.gallery.auth;

import com.photogallery.gallery.error.InvalidCredentialsException;
import com.photogallery.gallery.user.User;
import com.photogallery.gallery.user.UserRepository;
import java.util.Optional;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class LoginService {

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final JwtIssuer jwtIssuer;
    /** Hash compared against when the user does not exist, so both failure paths cost one bcrypt check. */
    private final String dummyHash;

    public LoginService(UserRepository users, PasswordEncoder passwordEncoder, JwtIssuer jwtIssuer) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.jwtIssuer = jwtIssuer;
        this.dummyHash = passwordEncoder.encode("dummy-password-for-timing");
    }

    public JwtIssuer.IssuedToken login(String username, String password) {
        Optional<User> user = users.findByUsername(username);
        String hash = user.map(User::getPasswordHash).orElse(dummyHash);
        boolean matches = passwordEncoder.matches(password, hash);
        if (user.isEmpty() || !matches) {
            throw new InvalidCredentialsException();
        }
        return jwtIssuer.issue(user.get());
    }
}
