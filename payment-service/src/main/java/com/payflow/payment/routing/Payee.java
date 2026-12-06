package com.payflow.payment.routing;

import jakarta.persistence.*;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Table(name = "payee")
public class Payee {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "payee_id", length = 32)
    private String payeeId;

    @Column(name = "payee_name", length = 64)
    private String payeeName;

    @Column(name = "bank_name", length = 64)
    private String bankName;

    @Column(name = "bsb", length = 7)
    private String bsb;

    @Column(name = "account_number", length = 34)
    private String accountNumber;

    @Column(name = "bic", length = 11)
    private String bic;

    @Column(name = "country", length = 2)
    private String country;

    public String getPayeeId() { return payeeId; }
    public String getPayeeName() { return payeeName; }
    public String getBankName() { return bankName; }
    public String getBsb() { return bsb; }
    public String getAccountNumber() { return accountNumber; }
    public String getBic() { return bic; }
    public String getCountry() { return country; }
}
